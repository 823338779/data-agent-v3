package com.metricplatform.runtimeimpl.persistence;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.metricplatform.runtimeimpl.helper.ConversationTranscript;
import com.metricplatform.runtimeimpl.persistence.entity.ChatSessionEntity;
import com.metricplatform.runtimeimpl.persistence.service.ChatRunService;
import com.metricplatform.runtimeimpl.persistence.service.ChatSessionService;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.session.Session;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.SessionRepository;
import org.springframework.ai.session.SessionService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 跨表事务的入口；不在模型或工具调用期间持有数据库事务。 */
@Service
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
public class PostgresSaver implements Saver {
    /** 事件所属的运行 ID，仅用于组织历史，不传入模型。 */
    private static final String RUN_ID = "runId";

    /** 维护会话标题、活动时间和接入同一会话的写锁。 */
    private final ChatSessionService sessions;
    /** 登记每次提问，锁定活动运行并提交终态。 */
    private final ChatRunService runs;
    /** 创建与业务会话同寿命的 JDBC Session，直到用户清空会话。 */
    private final SessionRepository sessionRepository;
    /** 通过 Spring AI 的事件日志写入和读取原生消息。 */
    private final SessionService messageSessions;

    @Override
    @Transactional
    public RunStartContext begin(String sessionId, UserMessage question) {
        if (sessions.createIfAbsent(sessionId, ConversationSummary.titleFrom(question.getText()))) {
            // SessionService.create 会设置默认到期时间，持久化历史使用无过期时间的 Session。
            sessionRepository.saveIfAbsent(Session.builder().id(sessionId).build());
        }
        sessions.lock(sessionId);
        if (runs.hasActive(sessionId)) throw new ActiveConversationRunException();
        List<ConversationRun> history = readRuns(sessionId);
        String runId = UUID.randomUUID().toString();
        runs.create(runId, sessionId);
        appendMessage(sessionId, runId, new UserMessage(question.getText()));
        sessions.touch(sessionId);
        return new RunStartContext(runId, history);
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
        appendMessage(sessionId, runId, ConversationTranscript.restoreToolReceipt(
                sequence, modelIteration, assistantSequence, result, durationMs));
    }

    @Override
    @Transactional
    public void finish(String runId, ConversationRunStatus status, String note, int sequence, int modelIteration,
            AssistantMessage finalMessage) {
        if (status == ConversationRunStatus.RUNNING) throw new IllegalArgumentException("必须提交终态");
        String sessionId = lockActiveRunAndGetSessionId(runId);
        if (finalMessage != null) {
            appendAssistantMessage(sessionId, runId, sequence, modelIteration, finalMessage, status != ConversationRunStatus.COMPLETED);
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
        messageSessions.delete(sessionId);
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
        appendMessage(sessionId, runId, ConversationTranscript.restoreAssistant(
                sequence, iteration, message.getText(), message.getToolCalls(), partial));
    }

    private void appendMessage(String sessionId, String runId, Message message) {
        messageSessions.appendEvent(SessionEvent.builder().sessionId(sessionId).message(message)
                .metadata(RUN_ID, runId).build());
    }

    private List<ConversationRun> readRuns(String sessionId) {
        Map<String, List<Message>> messagesByRunId = new HashMap<>();
        for (SessionEvent event : messageSessions.getEvents(sessionId)) {
            if (event.hasMessage() && event.getMetadata().get(RUN_ID) instanceof String runId) {
                messagesByRunId.computeIfAbsent(runId, key -> new ArrayList<>()).add(event.getMessage());
            }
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
