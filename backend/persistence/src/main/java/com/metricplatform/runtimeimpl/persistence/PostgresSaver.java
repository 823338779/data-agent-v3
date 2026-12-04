package com.metricplatform.runtimeimpl.persistence;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.metricplatform.runtimeimpl.persistence.entity.ChatMessageEntity;
import com.metricplatform.runtimeimpl.persistence.entity.ChatSessionEntity;
import com.metricplatform.runtimeimpl.persistence.service.ChatMessageService;
import com.metricplatform.runtimeimpl.persistence.service.ChatRunService;
import com.metricplatform.runtimeimpl.persistence.service.ChatSessionService;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 跨表事务的入口；不在模型或工具调用期间持有数据库事务。 */
@Service
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
public class PostgresSaver implements Saver {
    /** 维护会话标题、活动时间和接入同一会话的写锁。 */
    private final ChatSessionService sessions;
    /** 登记每次提问，锁定活动运行并提交终态。 */
    private final ChatRunService runs;
    /** 按运行内序号保存用户提问、助手输出和工具回执。 */
    private final ChatMessageService messages;

    @Override
    @Transactional
    public RunStartContext begin(String sessionId, UserMessage question) {
        sessions.createIfAbsent(sessionId, ConversationSummary.titleFrom(question.getText()));
        sessions.lock(sessionId);
        if (runs.hasActive(sessionId)) throw new ActiveConversationRunException();
        List<ConversationRun> history = readRuns(sessionId);
        String runId = UUID.randomUUID().toString();
        runs.create(runId, sessionId);
        messages.appendUser(runId, question);
        sessions.touch(sessionId);
        return new RunStartContext(runId, history);
    }

    @Override
    @Transactional
    public void appendAssistant(String runId, int sequence, int modelIteration, AssistantMessage message) {
        lockActiveRunAndGetSessionId(runId);
        messages.appendAssistant(runId, sequence, modelIteration, message, false);
    }

    @Override
    @Transactional
    public void appendToolResult(String runId, int sequence, int modelIteration, int assistantSequence,
            ToolResultPart result, long durationMs) {
        lockActiveRunAndGetSessionId(runId);
        messages.appendToolResult(runId, sequence, modelIteration, assistantSequence, result, durationMs);
    }

    @Override
    @Transactional
    public void finish(String runId, ConversationRunStatus status, String note, int sequence, int modelIteration,
            AssistantMessage finalMessage) {
        if (status == ConversationRunStatus.RUNNING) throw new IllegalArgumentException("必须提交终态");
        String sessionId = lockActiveRunAndGetSessionId(runId);
        if (finalMessage != null) {
            messages.appendAssistant(runId, sequence, modelIteration, finalMessage, status != ConversationRunStatus.COMPLETED);
        }
        if (!runs.finish(runId, status, note)) throw new IllegalStateException("运行已结束");
        sessions.touch(sessionId);
    }

    @Override
    public List<ConversationSummary> recent() {
        return sessions.recent().stream().map(PostgresSaver::summary).toList();
    }

    @Override
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Optional<ConversationSnapshot> snapshot(String sessionId) {
        return Optional.ofNullable(sessions.getById(sessionId))
                .map(session -> new ConversationSnapshot(summary(session), readRuns(sessionId)));
    }

    @Override
    @Transactional
    public void clear(String sessionId) {
        if (!sessions.lock(sessionId)) return;
        if (runs.hasActive(sessionId)) throw new ActiveConversationRunException();
        sessions.removeById(sessionId);
    }

    @Override
    public void interruptActive() {
        // 单实例冷启动：上一个进程留下的活动 Run 不会自动重放。
        runs.interruptActive(ConversationRun.RESTART_NOTE);
    }

    private List<ConversationRun> readRuns(String sessionId) {
        Map<String, List<Message>> messagesByRunId = new HashMap<>();
        for (ChatMessageEntity row : messages.forSession(sessionId)) {
            messagesByRunId.computeIfAbsent(row.getRunId(), key -> new ArrayList<>()).add(ChatMessageService.toMessage(row));
        }
        return runs.forSession(sessionId).stream().map(row -> new ConversationRun(row.getRunId(), ConversationRunStatus.valueOf(row.getRunStatus()),
                row.getStatusNote(), List.copyOf(messagesByRunId.getOrDefault(row.getRunId(), List.of())))).toList();
    }

    private String lockActiveRunAndGetSessionId(String runId) {
        String sessionId = runs.lockActive(runId);
        if (sessionId == null) throw new IllegalStateException("运行不存在或已结束");
        return sessionId;
    }

    private static ConversationSummary summary(ChatSessionEntity row) {
        return new ConversationSummary(row.getSessionId(), row.getTitle(), row.getUpdatedAt());
    }
}
