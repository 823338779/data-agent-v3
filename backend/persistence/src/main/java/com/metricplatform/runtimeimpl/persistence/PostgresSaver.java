package com.metricplatform.runtimeimpl.persistence;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.metricplatform.runtimeimpl.helper.ConversationTranscript;
import com.metricplatform.runtimeimpl.persistence.entity.ChatSessionEntity;
import com.metricplatform.runtimeimpl.persistence.service.ChatCheckpointService;
import com.metricplatform.runtimeimpl.persistence.service.ChatRunService;
import com.metricplatform.runtimeimpl.persistence.service.ChatSessionService;
import com.metricplatform.runtimeimpl.persistence.service.HistoryMessageService;
import com.metricplatform.runtimeimpl.persistence.service.HistorySessionService;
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
    private final HistorySessionService historySessions;
    private final HistoryMessageService historyMessages;
    private final ChatCheckpointService checkpoints;

    @Override
    @Transactional
    public RunStartContext begin(String sessionId, UserMessage question) {
        if (sessions.createIfAbsent(sessionId, ConversationSummary.titleFrom(question.getText()))) {
            historySessions.createIfAbsent(sessionId);
        }
        sessions.lock(sessionId);
        if (runs.hasActive(sessionId)) throw new ActiveConversationRunException();
        var checkpoint = checkpoints.restoreLatest(sessionId);
        List<ConversationRun> history = checkpoint.isPresent() ? List.of() : readRuns(sessionId);
        String runId = UUID.randomUUID().toString();
        runs.create(runId, sessionId);
        historyMessages.append(sessionId, runId, new UserMessage(question.getText()));
        sessions.touch(sessionId);
        return new RunStartContext(runId, history, checkpoint.orElse(null));
    }

    @Override
    @Transactional
    public void appendAssistant(String runId, int sequence, int modelIteration, AssistantMessage message) {
        String sessionId = lockActiveRunAndGetSessionId(runId);
        appendAssistantMessage(sessionId, runId, sequence, modelIteration, message, false);
    }

    @Override
    @Transactional
    public void appendToolResult(String runId, int sequence, int modelIteration, int assistantSequence,
            ToolResultPart result, long durationMs) {
        String sessionId = lockActiveRunAndGetSessionId(runId);
        historyMessages.append(sessionId, runId, ConversationTranscript.restoreToolReceipt(
                sequence, modelIteration, assistantSequence, result, durationMs));
    }

    @Override
    @Transactional
    public void saveCheckPoint(String runId, int sequence, int modelIteration, List<Message> modelInput, AssistantMessage answer) {
        String sessionId = lockActiveRunAndGetSessionId(runId);
        appendAssistantMessage(sessionId, runId, sequence, modelIteration, answer, false);
        var window = new ArrayList<>(modelInput);
        window.add(new AssistantMessage(answer.getText()));
        checkpoints.append(sessionId, runId, window);
        finishRun(sessionId, runId, ConversationRunStatus.COMPLETED, null);
    }

    @Override
    @Transactional
    public void finishIncomplete(String runId, ConversationRunStatus status, String note, int sequence, int modelIteration,
            AssistantMessage partialMessage) {
        if (status == ConversationRunStatus.RUNNING || status == ConversationRunStatus.COMPLETED) {
            throw new IllegalArgumentException("必须提交未完成运行的终态");
        }
        String sessionId = lockActiveRunAndGetSessionId(runId);
        if (partialMessage != null) {
            appendAssistantMessage(sessionId, runId, sequence, modelIteration, partialMessage, true);
        }
        finishRun(sessionId, runId, status, note);
    }

    private void finishRun(String sessionId, String runId, ConversationRunStatus status, String note) {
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
        historySessions.removeById(sessionId);
        sessions.removeById(sessionId);
    }

    @Override
    public void interruptActive() {
        // 单实例冷启动：上一个进程留下的活动 Run 不会自动重放。
        runs.interruptActive(ConversationRun.RESTART_NOTE);
    }

    private void appendAssistantMessage(String sessionId, String runId, int sequence, int iteration,
            AssistantMessage message, boolean partial) {
        // 历史只保存公开正文与工具请求，模型的隐藏推理和供应商元数据不落库。
        historyMessages.append(sessionId, runId, ConversationTranscript.restoreAssistant(
                sequence, iteration, message.getText(), message.getToolCalls(), partial));
    }

    private List<ConversationRun> readRuns(String sessionId) {
        var messagesByRunId = historyMessages.messagesByRun(sessionId);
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
