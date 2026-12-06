package com.dataagent.app;

import com.dataagent.model.persistence.Checkpoint;
import com.dataagent.model.persistence.ConversationRun;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.persistence.ConversationSnapshot;
import com.dataagent.model.persistence.ConversationSummary;
import com.dataagent.model.persistence.RunStartContext;
import com.dataagent.runtime.persistence.ActiveConversationRunException;
import com.dataagent.runtime.persistence.CheckpointSaver;
import com.dataagent.runtime.persistence.Saver;

import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.dataagent.model.account.AccountFailure;
import com.dataagent.runtime.helper.ConversationTranscript;
import com.dataagent.model.workflow.PendingQuestion;
import com.dataagent.runtime.workflow.ChatWorkflow;
import com.dataagent.runtime.workflow.ChildAgent;
import com.dataagent.model.workflow.WorkflowFeedback;
import com.dataagent.runtime.workflow.StaleWorkflowFeedbackException;
import com.dataagent.persistence.entity.ChatSessionEntity;
import com.dataagent.persistence.service.ChatRunService;
import com.dataagent.persistence.service.ChatSessionService;
import com.dataagent.persistence.service.HistoryMessageService;
import com.dataagent.persistence.service.HistorySessionService;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 跨表事务的入口；不在模型或工具调用期间持有数据库事务。 */
@Service
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
public class PostgresSaver {
    /** 维护会话标题、活动时间和接入同一会话的写锁。 */
    private final ChatSessionService sessions;
    /** 登记每次提问，锁定活动运行并提交终态。 */
    private final ChatRunService runs;
    private final HistorySessionService historySessions;
    private final HistoryMessageService historyMessages;
    private final CheckpointSaver checkpoints;
    private final JdbcTemplate jdbc;
    private final ObjectProvider<PostgresSaver> self;

    /** 捕获已认证身份；通过 Spring 代理进入每个短事务，异步任务不读取登录线程。 */
    public Saver forUser(UUID userId) {
        return forUser(userId, true);
    }

    public Saver forUser(UUID userId, boolean workflowRegistered) {
        return new UserSaver(userId, self.getObject(), workflowRegistered);
    }

    @Transactional
    public RunStartContext begin(UUID userId, String sessionId, UserMessage question) {
        return begin(userId, sessionId, question, null);
    }

    @Transactional
    public RunStartContext begin(UUID userId, String sessionId, UserMessage question, WorkflowFeedback feedback) {
        return begin(userId, sessionId, question, feedback, true);
    }

    @Transactional
    public RunStartContext begin(UUID userId, String sessionId, UserMessage question, WorkflowFeedback feedback, boolean workflowRegistered) {
        lockAccount(userId);
        if (sessions.createIfAbsent(userId, sessionId, ConversationSummary.titleFrom(question.getText()))) {
            historySessions.createIfAbsent(userId, sessionId);
        }
        if (!sessions.lock(userId, sessionId)) throw new AccountFailure(404, "NOT_FOUND", "会话不存在");
        if (runs.hasActive(userId, sessionId)) throw new ActiveConversationRunException();
        Optional<Checkpoint> checkpoint = checkpoints.getLatestCompleted(userId, sessionId);
        Map<String, Object> state = checkpoint.map(saved -> resumableState(saved, workflowRegistered)).orElseGet(Map::of);
        PendingQuestion pending = PendingQuestion.fromWorkflow(state.get("workflow"));
        if (pending == null ? feedback != null : !pending.matches(feedback)) {
            throw new StaleWorkflowFeedbackException();
        }
        if (pending != null) ChildAgent.verifyCheckpoint((Map<?, ?>) state.get("workflow"));
        String runId = UUID.randomUUID().toString();
        runs.create(userId, runId, sessionId);
        historyMessages.append(userId, sessionId, runId, new UserMessage(question.getText()));
        sessions.touch(userId, sessionId);
        return new RunStartContext(runId, state, checkpoint.isPresent());
    }

    @Transactional
    public void appendAssistant(UUID userId, String runId, int sequence, int modelIteration, AssistantMessage message) {
        String sessionId = lockActiveRunAndGetSessionId(userId, runId);
        appendAssistantMessage(userId, sessionId, runId, sequence, modelIteration, message, false);
    }

    @Transactional
    public void appendToolResult(UUID userId, String runId, int sequence, int modelIteration, int assistantSequence,
            ToolResultPart result, long durationMs) {
        String sessionId = lockActiveRunAndGetSessionId(userId, runId);
        historyMessages.append(userId, sessionId, runId, ConversationTranscript.restoreToolReceipt(
                sequence, modelIteration, assistantSequence, result, durationMs));
    }

    @Transactional
    public void finishCompleted(UUID userId, String runId, int sequence, int modelIteration, Map<String, Object> state, AssistantMessage answer) {
        String sessionId = lockActiveRunAndGetSessionId(userId, runId);
        appendAssistantMessage(userId, sessionId, runId, sequence, modelIteration, answer, false);
        checkpoints.put(userId, sessionId, runId, state);
        finishRun(userId, sessionId, runId, ConversationRunStatus.COMPLETED, null);
    }

    @Transactional
    public void finishIncomplete(UUID userId, String runId, ConversationRunStatus status, String note, int sequence, int modelIteration,
            AssistantMessage partialMessage) {
        if (status == ConversationRunStatus.RUNNING || status == ConversationRunStatus.COMPLETED) {
            throw new IllegalArgumentException("必须提交未完成运行的终态");
        }
        String sessionId = lockActiveRunAndGetSessionId(userId, runId);
        if (partialMessage != null) {
            appendAssistantMessage(userId, sessionId, runId, sequence, modelIteration, partialMessage, true);
        }
        finishRun(userId, sessionId, runId, status, note);
    }

    private void finishRun(UUID userId, String sessionId, String runId, ConversationRunStatus status, String note) {
        if (!runs.finish(userId, runId, status, note)) throw new IllegalStateException("运行已结束");
        sessions.touch(userId, sessionId);
    }

    public List<ConversationSummary> recent(UUID userId) {
        return sessions.recent(userId).stream().map(PostgresSaver::summary).toList();
    }

    @Transactional(readOnly = true, isolation = Isolation.SERIALIZABLE)
    public Optional<ConversationSnapshot> snapshot(UUID userId, String sessionId) {
        return snapshot(userId, sessionId, true);
    }

    @Transactional(readOnly = true, isolation = Isolation.SERIALIZABLE)
    public Optional<ConversationSnapshot> snapshot(UUID userId, String sessionId, boolean workflowRegistered) {
        return Optional.ofNullable(sessions.find(userId, sessionId))
                .map(session -> new ConversationSnapshot(summary(session), readRuns(userId, sessionId),
                        checkpoints.getLatestCompleted(userId, sessionId)
                                .map(saved -> PendingQuestion.fromWorkflow(resumableState(saved, workflowRegistered).get("workflow"))).orElse(null)));
    }

    private static Map<String, Object> resumableState(Checkpoint saved, boolean workflowRegistered) {
        Map<String, Object> state = saved.state();
        if (!workflowRegistered && state.get("workflow") instanceof Map<?, ?> graph && !ChatWorkflow.isIndependentChatWait(graph)) {
            Map<String, Object> chat = new HashMap<>(state);
            chat.remove("workflow");
            return chat;
        }
        return state;
    }

    @Transactional
    public void clear(UUID userId, String sessionId) {
        lockAccount(userId);
        if (!sessions.lock(userId, sessionId)) throw new AccountFailure(404, "NOT_FOUND", "会话不存在");
        if (runs.hasActive(userId, sessionId)) throw new ActiveConversationRunException();
        if (Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM git_change_set WHERE user_id=? AND session_id=? AND status='SUBMITTING')",
                Boolean.class, userId, sessionId))) {
            throw new AccountFailure(409, "COMMIT_PENDING", "提交结果尚未确认");
        }
        sessions.delete(userId, sessionId);
    }

    public void interruptActive() {
        // 单实例冷启动：上一个进程留下的活动 Run 不会自动重放。
        runs.interruptActive(ConversationRun.RESTART_NOTE);
    }

    private void appendAssistantMessage(UUID userId, String sessionId, String runId, int sequence, int iteration,
            AssistantMessage message, boolean partial) {
        // 历史只保存公开正文与工具请求，模型的隐藏推理和供应商元数据不落库。
        historyMessages.append(userId, sessionId, runId, ConversationTranscript.restoreAssistant(
                sequence, iteration, message.getText(), message.getToolCalls(), partial));
    }

    private List<ConversationRun> readRuns(UUID userId, String sessionId) {
        Map<String, List<Message>> messagesByRunId = historyMessages.messagesByRun(userId, sessionId);
        return runs.forSession(userId, sessionId).stream().map(row -> new ConversationRun(row.getRunId(), ConversationRunStatus.valueOf(row.getRunStatus()),
                row.getStatusNote(), List.copyOf(messagesByRunId.getOrDefault(row.getRunId(), List.of())))).toList();
    }

    private String lockActiveRunAndGetSessionId(UUID userId, String runId) {
        String sessionId = runs.lockActive(userId, runId);
        if (sessionId == null) throw new IllegalStateException("运行不存在或已结束");
        return sessionId;
    }

    private void lockAccount(UUID userId) {
        jdbc.queryForObject("SELECT user_id FROM user_account WHERE user_id=? FOR UPDATE", UUID.class, userId);
    }

    private static ConversationSummary summary(ChatSessionEntity row) {
        return new ConversationSummary(row.getSessionId(), row.getTitle(), row.getUpdatedAt());
    }

    private record UserSaver(UUID userId, PostgresSaver delegate, boolean workflowRegistered) implements Saver {
        @Override
        public RunStartContext begin(String sessionId, UserMessage question) {
            return delegate.begin(userId, sessionId, question, null, workflowRegistered);
        }

        @Override
        public RunStartContext begin(String sessionId, UserMessage question, WorkflowFeedback feedback) {
            return delegate.begin(userId, sessionId, question, feedback, workflowRegistered);
        }

        @Override
        public void appendAssistant(String runId, int sequence, int modelIteration, AssistantMessage message) {
            delegate.appendAssistant(userId, runId, sequence, modelIteration, message);
        }

        @Override
        public void appendToolResult(String runId, int sequence, int modelIteration, int assistantSequence,
                ToolResultPart result, long durationMs) {
            delegate.appendToolResult(userId, runId, sequence, modelIteration, assistantSequence, result, durationMs);
        }

        @Override
        public void finishCompleted(String runId, int sequence, int modelIteration, Map<String, Object> state, AssistantMessage answer) {
            delegate.finishCompleted(userId, runId, sequence, modelIteration, state, answer);
        }

        @Override
        public void finishIncomplete(String runId, ConversationRunStatus status, String note, int sequence, int modelIteration,
                AssistantMessage partialMessage) {
            delegate.finishIncomplete(userId, runId, status, note, sequence, modelIteration, partialMessage);
        }

        @Override
        public List<ConversationSummary> recent() {
            return delegate.recent(userId);
        }

        @Override
        public Optional<ConversationSnapshot> snapshot(String sessionId) {
            return delegate.snapshot(userId, sessionId, workflowRegistered);
        }

        @Override
        public void clear(String sessionId) {
            delegate.clear(userId, sessionId);
        }

        @Override
        public void interruptActive() {
            throw new UnsupportedOperationException("全局运行收尾仅用于服务启动");
        }
    }
}
