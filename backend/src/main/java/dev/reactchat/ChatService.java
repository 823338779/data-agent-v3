package dev.reactchat;

import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.agent.hook.skills.SkillsAgentHook;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@Service
class ChatService {
    private static final Logger LOG = LoggerFactory.getLogger(ChatService.class);
    private static final String NEW_TITLE = "新对话";
    private static final int TITLE_LENGTH = 24;
    private static final String INSERT_SESSION = """
            INSERT INTO chat_session (id, title) VALUES (?, ?) RETURNING id, title, updated_at
            """;
    private static final String LIST_SESSIONS = "SELECT id, title, updated_at FROM chat_session ORDER BY updated_at DESC, id";
    private static final String SESSION_EXISTS = "SELECT count(*) FROM chat_session WHERE id = ?";
    private static final String LIST_TURNS = "SELECT question, answer FROM chat_turn WHERE session_id = ? ORDER BY sequence";
    private static final String LOCK_SESSION = """
            SELECT checkpoint_id, node_id, next_node_id, state_data FROM chat_session WHERE id = ? FOR UPDATE NOWAIT
            """;
    private static final String FIND_TURN = "SELECT question, answer FROM chat_turn WHERE session_id = ? AND request_id = ?";
    private static final String INSERT_TURN = "INSERT INTO chat_turn(session_id, request_id, question, answer) VALUES(?,?,?,?)";
    private static final String SAVE_SESSION = """
            UPDATE chat_session SET title = CASE WHEN state_data IS NULL THEN ? ELSE title END,
            updated_at = clock_timestamp(), checkpoint_id = ?, node_id = ?, next_node_id = ?, state_data = ? WHERE id = ?
            """;

    /** 数据库会话和消息入口。 */
    private final JdbcClient jdbc;
    /** 用于每轮推理的对话模型。 */
    private final ChatModel model;
    /** 时区时间查询工具。 */
    private final ToolCallback timeTool;
    /** 提供技能发现与正文读取的框架钩子。 */
    private final SkillsAgentHook skills;

    ChatService(JdbcClient jdbc, ChatModel model, ToolCallback timeTool, SkillsAgentHook skills) {
        this.jdbc = jdbc;
        this.model = model;
        this.timeTool = timeTool;
        this.skills = skills;
    }

    /** id 标识会话，title 与 updatedAt 用于侧栏显示及排序。 */
    record Session(UUID id, String title, OffsetDateTime updatedAt) { }
    /** question 与 answer 是同一次成功对话的两条可见消息。 */
    record Turn(String question, String answer) { }
    /** 数据库中的框架检查点元数据和序列化状态，空状态代表首次对话。 */
    private record Snapshot(String checkpointId, String nodeId, String nextNodeId, byte[] stateData) {
        Checkpoint restore() throws IOException, ClassNotFoundException {
            if (stateData == null) {
                return null;
            }
            return Checkpoint.builder().id(checkpointId).nodeId(nodeId).nextNodeId(nextNodeId)
                    .state(StateGraph.DEFAULT_JACKSON_SERIALIZER.dataFromBytes(stateData)).build();
        }
    }

    Session create() {
        return jdbc.sql(INSERT_SESSION).params(UUID.randomUUID(), NEW_TITLE).query(Session.class).single();
    }

    List<Session> sessions() {
        return jdbc.sql(LIST_SESSIONS).query(Session.class).list();
    }

    List<Turn> turns(UUID sessionId) {
        if (jdbc.sql(SESSION_EXISTS).param(sessionId).query(Integer.class).single() == 0) {
            throw missingSession();
        }
        return jdbc.sql(LIST_TURNS).param(sessionId).query(Turn.class).list();
    }

    @Transactional(rollbackFor = Exception.class)
    public Turn send(UUID sessionId, UUID requestId, String question) throws Exception {
        // 同一会话同时只运行一轮。重复送达的请求直接读取已提交的结果。
        Snapshot saved = jdbc.sql(LOCK_SESSION).param(sessionId).query(Snapshot.class).optional()
                .orElseThrow(ChatService::missingSession);
        Turn previous = jdbc.sql(FIND_TURN).params(sessionId, requestId).query(Turn.class).optional().orElse(null);
        if (previous != null) {
            if (!previous.question().equals(question)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "同一请求标识已用于其他消息");
            }
            return previous;
        }

        // 从最近成功的轮次恢复，模型或工具失败时回滚本轮。
        Checkpoint restored = saved.restore();
        AgentRuntime.Result result;
        try {
            result = AgentRuntime.run(sessionId, question, restored, model, timeTool, skills);
        } catch (Exception ex) {
            LOG.warn("会话 {} 的 Agent 调用失败，异常类型 {}", sessionId, ex.getClass().getSimpleName());
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "模型调用失败，请检查模型配置后重试");
        }

        // 回复与检查点原子提交。标题按 Unicode 码点截断，保留完整字符。
        Checkpoint checkpoint = result.checkpoint();
        int length = Math.min(TITLE_LENGTH, question.codePointCount(0, question.length()));
        String title = question.substring(0, question.offsetByCodePoints(0, length));
        byte[] state = StateGraph.DEFAULT_JACKSON_SERIALIZER.dataToBytes(checkpoint.getState());
        jdbc.sql(SAVE_SESSION).params(title, checkpoint.getId(), checkpoint.getNodeId(), checkpoint.getNextNodeId(),
                state, sessionId).update();
        jdbc.sql(INSERT_TURN).params(sessionId, requestId, question, result.answer()).update();
        return new Turn(question, result.answer());
    }

    private static ResponseStatusException missingSession() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "会话不存在");
    }
}
