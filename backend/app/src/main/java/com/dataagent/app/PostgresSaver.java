package com.dataagent.app;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.persistence.Checkpoint;
import com.dataagent.model.persistence.CheckpointState;
import com.dataagent.model.persistence.CheckpointState.SystemState;
import com.dataagent.model.persistence.ConversationRun;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.persistence.ConversationSnapshot;
import com.dataagent.model.persistence.ConversationSummary;
import com.dataagent.model.persistence.RunStartContext;
import com.dataagent.runtime.persistence.ActiveConversationRunException;
import com.dataagent.runtime.persistence.CheckpointSaver;
import com.dataagent.runtime.persistence.Saver;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.dataagent.model.account.AccountFailure;
import com.dataagent.runtime.helper.ConversationTranscript;
import com.dataagent.model.workflow.PendingQuestion;
import com.dataagent.tool.workflow.AskUserTool;
import com.dataagent.model.persistence.CheckpointState.ChatOrigin;
import com.dataagent.runtime.workflow.ChildAgent;
import com.dataagent.model.workflow.WorkflowFeedback;
import com.dataagent.runtime.workflow.StaleWorkflowFeedbackException;
import com.dataagent.persistence.entity.ChatSessionEntity;
import com.dataagent.persistence.service.ChatRunService;
import com.dataagent.persistence.service.ChatSessionService;
import com.dataagent.persistence.service.HistoryMessageService;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 跨表事务的入口；不在模型或工具调用期间持有数据库事务。 */
@Service
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
public class PostgresSaver implements Saver {
    private static final String LEGACY_CHAT_NODE = "__chat_ask_user__";

    /** 维护会话标题、活动时间和接入同一会话的写锁。 */
    private final ChatSessionService sessions;
    /** 登记每次提问，锁定活动运行并提交终态。 */
    private final ChatRunService runs;
    private final HistoryMessageService historyMessages;
    private final CheckpointSaver checkpoints;
    private final JdbcTemplate jdbc;

    @Override
    @Transactional
    public RunStartContext begin(AccountIdentity identity, String sessionId, UserMessage question,
            WorkflowFeedback feedback, boolean workflowRegistered) {
        UUID userId = identity.userId();
        lockAccount(userId);
        sessions.createIfAbsent(userId, sessionId, ConversationSummary.titleFrom(question.getText()));
        if (!sessions.lock(userId, sessionId)) throw new AccountFailure(404, "NOT_FOUND", "会话不存在");
        if (runs.hasActive(userId, sessionId)) throw new ActiveConversationRunException();
        Optional<Checkpoint> checkpoint = checkpoints.getLatestCompleted(userId, sessionId);
        CheckpointState state = checkpoint.map(saved -> resumableState(saved, workflowRegistered)).orElseGet(CheckpointState::empty);
        PendingQuestion pending = state.system().pendingQuestion();
        if (pending == null ? feedback != null : !pending.matches(feedback)) {
            throw new StaleWorkflowFeedbackException();
        }
        if (state.system().chatPending() != null) {
            List<Message> messages = state.system().messages();
            pending.verifyAgainst((AssistantMessage) messages.get(messages.size() - 1));
        } else if (pending != null) {
            Map<String, Object> graph = state.system().workflow();
            List<Message> history = ChildAgent.verifyCheckpoint(graph);
            if (LEGACY_CHAT_NODE.equals(graph.get("nextNode"))) {
                ChatOrigin origin = new ChatOrigin((String) graph.get("originalQuestion"),
                        (String) graph.get("askedAt"), (String) graph.get("startWorkflow"));
                state = new CheckpointState(new SystemState(history, Map.of(), pending, origin), state.businessData());
            }
        }
        String runId = UUID.randomUUID().toString();
        runs.create(userId, runId, sessionId);
        historyMessages.append(userId, sessionId, runId, new UserMessage(question.getText()));
        sessions.touch(userId, sessionId);
        return new RunStartContext(runId, state, checkpoint.isPresent());
    }

    @Override
    @Transactional
    public void appendAssistant(AccountIdentity identity, String runId, int sequence, int modelIteration, AssistantMessage message) {
        UUID userId = identity.userId();
        String sessionId = lockActiveRunAndGetSessionId(userId, runId);
        appendAssistantMessage(userId, sessionId, runId, sequence, modelIteration, message, false);
    }

    @Override
    @Transactional
    public void appendToolResult(AccountIdentity identity, String runId, int sequence, int modelIteration, int assistantSequence,
            ToolResultPart result, long durationMs) {
        UUID userId = identity.userId();
        String sessionId = lockActiveRunAndGetSessionId(userId, runId);
        historyMessages.append(userId, sessionId, runId, ConversationTranscript.restoreToolReceipt(
                sequence, modelIteration, assistantSequence, result, durationMs));
    }

    @Override
    @Transactional
    public void finishCompleted(AccountIdentity identity, String runId, int sequence, int modelIteration,
            CheckpointState state, AssistantMessage answer) {
        UUID userId = identity.userId();
        String sessionId = lockActiveRunAndGetSessionId(userId, runId);
        appendAssistantMessage(userId, sessionId, runId, sequence, modelIteration, answer, false);
        checkpoints.put(userId, sessionId, runId, state);
        finishRun(userId, sessionId, runId, ConversationRunStatus.COMPLETED, null);
    }

    @Override
    @Transactional
    public void finishIncomplete(AccountIdentity identity, String runId, ConversationRunStatus status, String note,
            int sequence, int modelIteration, AssistantMessage partialMessage) {
        UUID userId = identity.userId();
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

    @Override
    public List<ConversationSummary> recent(AccountIdentity identity) {
        UUID userId = identity.userId();
        return sessions.recent(userId).stream().map(PostgresSaver::summary).toList();
    }

    @Override
    @Transactional(readOnly = true, isolation = Isolation.SERIALIZABLE)
    public Optional<ConversationSnapshot> snapshot(AccountIdentity identity, String sessionId, boolean workflowRegistered) {
        UUID userId = identity.userId();
        return Optional.ofNullable(sessions.find(userId, sessionId))
                .map(session -> new ConversationSnapshot(summary(session), readRuns(userId, sessionId),
                        checkpoints.getLatestCompleted(userId, sessionId)
                                .map(saved -> resumableState(saved, workflowRegistered).system().pendingQuestion()).orElse(null)));
    }

    private static CheckpointState resumableState(Checkpoint saved, boolean workflowRegistered) {
        CheckpointState state = saved.state();
        Map<String, Object> graph = state.system().workflow();
        // 旧版可能停在业务工具的审批处。保留聊天历史，让过期反馈走现有的冲突响应。
        boolean obsoleteWait = graph.get("child") instanceof Map<?, ?> child
                && child.get("interruption") instanceof Map<?, ?> interruption
                && !AskUserTool.NAME.equals(interruption.get("toolName"));
        boolean legacyChatQuestion = LEGACY_CHAT_NODE.equals(graph.get("nextNode"))
                && !graph.containsKey("startWorkflow") && !graph.containsKey("requestedWorkflow");
        if (obsoleteWait || (!workflowRegistered && !graph.isEmpty() && !legacyChatQuestion)) {
            return new CheckpointState(new SystemState(state.system().messages(), Map.of(), state.system().chatPending(),
                    state.system().chatOrigin()), state.businessData());
        }
        return state;
    }

    @Override
    public void rename(AccountIdentity identity, String sessionId, String title) {
        if (!sessions.rename(identity.userId(), sessionId, title)) {
            throw new AccountFailure(404, "NOT_FOUND", "会话不存在");
        }
    }

    @Override
    @Transactional
    public void clear(AccountIdentity identity, String sessionId) {
        UUID userId = identity.userId();
        lockAccount(userId);
        if (!sessions.lock(userId, sessionId)) throw new AccountFailure(404, "NOT_FOUND", "会话不存在");
        if (runs.hasActive(userId, sessionId)) throw new ActiveConversationRunException();
        if (Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM git_change_set WHERE user_id=? AND session_id=? AND status='SUBMITTING' AND NOT is_deleted)",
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
        jdbc.queryForObject("SELECT user_id FROM user_account WHERE user_id=? AND NOT is_deleted FOR UPDATE", UUID.class, userId);
    }

    private static ConversationSummary summary(ChatSessionEntity row) {
        return new ConversationSummary(row.getSessionId(), row.getTitle(), row.getUpdatedAt());
    }
}
