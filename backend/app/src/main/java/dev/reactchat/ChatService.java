package dev.reactchat;

import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.agent.hook.Hook;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.reactchat.persistence.ArtifactMapper;
import dev.reactchat.persistence.ChatSessionRow;
import dev.reactchat.persistence.ChatStore;
import dev.reactchat.persistence.ChatTurnRow;
import dev.tool.git.GitRepository;
import dev.tool.ToolTurn;
import dev.tool.git.GiteaClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@Service
class ChatService {
    private static final Logger LOG = LoggerFactory.getLogger(ChatService.class);
    private static final String NEW_TITLE = "新对话";
    private static final int TITLE_LENGTH = 24;
    private static final TypeReference<List<TurnEvents.ToolCall>> CALL_LIST = new TypeReference<>() { };

    /** 数据库会话和消息入口。 */
    private final ChatStore store;
    private final ArtifactMapper artifactMapper;
    /** 用于每轮推理的对话模型。 */
    private final ChatModel model;
    /** 每轮提供给框架的本地业务工具。 */
    private final List<ToolCallback> tools;
    private final GiteaClient gitea;
    /** 技能发现及当前模型启用的历史压缩钩子。 */
    private final List<Hook> hooks;
    /** 编解码历史轮次的工具调用列表。 */
    private final ObjectMapper mapper;

    ChatService(ChatStore store, ChatModel model, List<ToolCallback> tools, GiteaClient gitea,
                List<Hook> hooks, ObjectMapper mapper, ArtifactMapper artifactMapper) {
        this.store = store;
        this.artifactMapper = artifactMapper;
        this.model = model;
        this.tools = List.copyOf(tools);
        this.gitea = gitea;
        this.hooks = List.copyOf(hooks);
        this.mapper = mapper;
    }

    /** id 标识会话，title 与 updatedAt 用于侧栏显示及排序。 */
    record Session(UUID id, String title, OffsetDateTime updatedAt) { }
    /** question 与 answer 是同一轮的可见消息，tools 为该轮实际执行的工具调用记录。 */
    record Turn(String question, String answer, List<TurnEvents.ToolCall> tools) { }

    Session create() {
        return toSession(store.createSession(NEW_TITLE));
    }

    List<Session> sessions() {
        return store.listSessions().stream().map(ChatService::toSession).toList();
    }

    List<Turn> turns(UUID sessionId) {
        if (!store.sessionExists(sessionId)) {
            throw missingSession();
        }
        return store.listTurns(sessionId).stream().map(this::readTurn).toList();
    }

    private static Session toSession(ChatSessionRow row) {
        return new Session(row.getId(), row.getTitle(), row.getUpdatedAt());
    }

    private Turn readTurn(ChatTurnRow row) {
        try {
            return new Turn(row.getQuestion(), row.getAnswer(), mapper.readValue(row.getToolCalls(), CALL_LIST));
        } catch (IOException ex) {
            throw new UncheckedIOException("工具调用记录格式错误", ex);
        }
    }

    private static Checkpoint restoreCheckpoint(ChatSessionRow row) throws IOException, ClassNotFoundException {
        // 检查点的解码依赖 Agent 框架，由应用层完成。
        byte[] stateData = row.getStateData();
        if (stateData == null) {
            return null;
        }
        return Checkpoint.builder().id(row.getCheckpointId()).nodeId(row.getNodeId()).nextNodeId(row.getNextNodeId())
                .state(StateGraph.DEFAULT_JACKSON_SERIALIZER.dataFromBytes(stateData)).build();
    }

    @Transactional(rollbackFor = Exception.class)
    public Turn send(UUID sessionId, UUID requestId, String question, TurnEvents events) throws Exception {
        // 同一会话同时只运行一轮。重复送达的请求直接读取已提交的结果。
        ChatSessionRow saved;
        try {
            saved = store.lockSession(sessionId).orElseThrow(ChatService::missingSession);
        } catch (CannotAcquireLockException | QueryTimeoutException ex) {
            // H2 通过 JDBC 超时异常报告 NOWAIT 冲突，仅在申请会话锁时转为 HTTP 409。
            throw new ResponseStatusException(HttpStatus.CONFLICT, "此会话正在回复，请稍后重试", ex);
        }
        Turn previous = store.findTurn(sessionId, requestId).map(this::readTurn).orElse(null);
        if (previous != null) {
            if (!previous.question().equals(question)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "同一请求标识已用于其他消息");
            }
            return previous;
        }

        // 从最近成功的轮次恢复，模型或工具失败时回滚本轮。
        Checkpoint restored = restoreCheckpoint(saved);
        AgentRuntime.Result result;
        ToolTurn toolTurn = new ToolTurn(sessionId, new GitRepository(gitea));
        try {
            result = AgentRuntime.run(toolTurn, question, restored, model, tools, hooks, events);
        } catch (Exception ex) {
            LOG.warn("会话 {} 的 Agent 调用失败，异常类型 {}", sessionId, ex.getClass().getSimpleName());
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "模型调用失败，请检查模型配置后重试");
        }

        // 回复与检查点原子提交。标题按 Unicode 码点截断，保留完整字符。
        Checkpoint checkpoint = result.checkpoint();
        int length = Math.min(TITLE_LENGTH, question.codePointCount(0, question.length()));
        String title = question.substring(0, question.offsetByCodePoints(0, length));
        byte[] state = StateGraph.DEFAULT_JACKSON_SERIALIZER.dataToBytes(checkpoint.getState());
        store.saveCheckpoint(sessionId, title, checkpoint.getId(), checkpoint.getNodeId(),
                checkpoint.getNextNodeId(), state);
        Turn turn = new Turn(question, result.answer(), events.tools());
        store.insertTurn(sessionId, requestId, question, turn.answer(), mapper.writeValueAsString(turn.tools()));
        for (ToolTurn.Artifact file : toolTurn.artifacts()) {
            artifactMapper.insert(file.id(), sessionId, file.filename(), file.content());
        }
        return turn;
    }

    private static ResponseStatusException missingSession() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "会话不存在");
    }
}
