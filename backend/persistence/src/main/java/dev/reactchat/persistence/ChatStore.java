package dev.reactchat.persistence;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** 使用 MyBatis-Plus 读写会话、已完成轮次与图检查点。 */
@Repository
public class ChatStore {
    private static final String LOCK_NOWAIT = "FOR UPDATE NOWAIT";
    private static final String TITLE_IF_FIRST = "title = CASE WHEN state_data IS NULL THEN {0} ELSE title END";

    /** 会话表访问入口。 */
    private final ChatSessionMapper sessions;
    /** 轮次表访问入口。 */
    private final ChatTurnMapper turns;

    public ChatStore(ChatSessionMapper sessions, ChatTurnMapper turns) {
        this.sessions = sessions;
        this.turns = turns;
    }

    public ChatSessionRow createSession(String title) {
        // 以 H2 的微秒精度写入创建时间，使创建接口与后续查询返回一致的时间。
        ChatSessionRow session = new ChatSessionRow();
        session.setId(UUID.randomUUID());
        session.setTitle(title);
        session.setUpdatedAt(OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS));
        sessions.insert(session);
        return session;
    }

    public List<ChatSessionRow> listSessions() {
        // 侧栏只读取摘要字段，避免加载检查点二进制数据。
        return sessions.selectList(Wrappers.lambdaQuery(ChatSessionRow.class)
                .select(ChatSessionRow::getId, ChatSessionRow::getTitle, ChatSessionRow::getUpdatedAt)
                .orderByDesc(ChatSessionRow::getUpdatedAt)
                .orderByAsc(ChatSessionRow::getId));
    }

    public boolean sessionExists(UUID sessionId) {
        return sessions.exists(Wrappers.lambdaQuery(ChatSessionRow.class).eq(ChatSessionRow::getId, sessionId));
    }

    public List<ChatTurnRow> listTurns(UUID sessionId) {
        return turns.selectList(Wrappers.lambdaQuery(ChatTurnRow.class)
                .eq(ChatTurnRow::getSessionId, sessionId)
                .orderByAsc(ChatTurnRow::getSequence));
    }

    /** 在调用者的事务中获取指定会话的行锁。已有执行占用时立即报错。 */
    public Optional<ChatSessionRow> lockSession(UUID sessionId) {
        return Optional.ofNullable(sessions.selectOne(Wrappers.lambdaQuery(ChatSessionRow.class)
                .select(ChatSessionRow::getId, ChatSessionRow::getCheckpointId, ChatSessionRow::getNodeId,
                        ChatSessionRow::getNextNodeId, ChatSessionRow::getStateData)
                .eq(ChatSessionRow::getId, sessionId)
                .last(LOCK_NOWAIT)));
    }

    public Optional<ChatTurnRow> findTurn(UUID sessionId, UUID requestId) {
        return Optional.ofNullable(turns.selectOne(Wrappers.lambdaQuery(ChatTurnRow.class)
                .eq(ChatTurnRow::getSessionId, sessionId)
                .eq(ChatTurnRow::getRequestId, requestId)));
    }

    public void saveCheckpoint(UUID sessionId, String firstTitle, String checkpointId, String nodeId,
                               String nextNodeId, byte[] stateData) {
        // 标题只在首次保存时生成；参数由 MyBatis-Plus 绑定到更新语句。
        sessions.update(Wrappers.lambdaUpdate(ChatSessionRow.class)
                .eq(ChatSessionRow::getId, sessionId)
                .setSql(TITLE_IF_FIRST, firstTitle)
                .set(ChatSessionRow::getUpdatedAt, OffsetDateTime.now(ZoneOffset.UTC))
                .set(ChatSessionRow::getCheckpointId, checkpointId)
                .set(ChatSessionRow::getNodeId, nodeId)
                .set(ChatSessionRow::getNextNodeId, nextNodeId)
                .set(ChatSessionRow::getStateData, stateData));
    }

    public void insertTurn(UUID sessionId, UUID requestId, String question, String answer, String toolCalls) {
        // 顺序号由 H2 生成，数据库唯一约束保护请求幂等。
        ChatTurnRow row = new ChatTurnRow();
        row.setSessionId(sessionId);
        row.setRequestId(requestId);
        row.setQuestion(question);
        row.setAnswer(answer);
        row.setToolCalls(toolCalls);
        turns.insert(row);
    }
}
