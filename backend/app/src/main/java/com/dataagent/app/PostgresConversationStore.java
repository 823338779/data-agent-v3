package com.dataagent.app;

import com.dataagent.app.ods.OdsBindingService;
import com.dataagent.app.workflow.DbtModelingWorkflow;
import com.dataagent.model.account.AccountException;
import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AcceptedRun;
import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.agent.ContextCompression;
import com.dataagent.model.agent.RunContext;
import com.dataagent.model.api.ChatRequest;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.chat.QuestionReply;
import com.dataagent.model.chat.UserAnswer;
import com.dataagent.model.exception.ActiveConversationRunException;
import com.dataagent.model.exception.StaleQuestionReplyException;
import com.dataagent.model.persistence.ConversationHistoryView;
import com.dataagent.model.persistence.ConversationHistoryEvent;
import com.dataagent.model.persistence.ConversationRun;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.persistence.ConversationSummary;
import com.dataagent.model.workflow.WorkflowPauseCommit;
import com.dataagent.model.workflow.WorkflowNodeProgress;
import com.dataagent.model.workflow.WorkflowNodeStatus;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.persistence.entity.ChatCheckpointEntity;
import com.dataagent.persistence.entity.ChatRunEntity;
import com.dataagent.persistence.entity.ChatSessionEntity;
import com.dataagent.persistence.service.ChatCheckpointPersistenceService;
import com.dataagent.persistence.service.ChatRunPersistenceService;
import com.dataagent.persistence.service.ChatSessionPersistenceService;
import com.dataagent.persistence.service.GitChangeSetPersistenceService;
import com.dataagent.persistence.service.HistoryMessagePersistenceService;
import com.dataagent.persistence.service.HistoryMessages;
import com.dataagent.persistence.service.UserAccountPersistenceService;
import com.dataagent.persistence.service.WorkflowInstancePersistenceService;
import com.dataagent.runtime.helper.ConversationTranscript;
import com.dataagent.runtime.persistence.ConversationStore;
import com.dataagent.runtime.workflow.WorkflowGraph;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.MessagePart;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

/** 跨表事务的入口；不在模型或工具调用期间持有数据库事务。 */
@Service
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
public class PostgresConversationStore implements ConversationStore {

    /** 维护会话标题、活动时间和接入同一会话的写锁。 */
    private final ChatSessionPersistenceService chatSessionPersistenceService;
    private final OdsBindingService odsBindings;
    private final RunContextFactory runContexts;
    /** 登记每次提问，锁定活动运行并提交终态。 */
    private final ChatRunPersistenceService chatRunPersistenceService;
    private final HistoryMessagePersistenceService historyMessagePersistenceService;
    private final ChatCheckpointPersistenceService checkpoints;
    private final WorkflowInstancePersistenceService workflowStore;
    private final UserAccountPersistenceService userAccountPersistenceService;
    private final GitChangeSetPersistenceService gitChangeSetPersistenceService;

    @Transactional
    public AcceptedRun begin(AccountIdentity identity, ChatRequest request) {
        String sessionId = request.getSessionId();
        String question = request.getMessage();
        QuestionReply questionReply = request.getQuestionReply();
        UUID userId = identity.userId();
        lockAccount(userId);
        // 创建会话
        chatSessionPersistenceService.createIfAbsent(userId, sessionId, ConversationSummary.titleFrom(question));
        ChatSessionEntity session = chatSessionPersistenceService.lockAndGet(userId, sessionId);
        if (session == null) {
            throw new AccountException(404, "NOT_FOUND", "会话不存在");
        }
        if (chatRunPersistenceService.hasActive(userId, sessionId)) {
            throw new ActiveConversationRunException();
        }
        // 获取Checkpoint
        Optional<ChatCheckpointEntity> checkpoint = checkpoints.getLatestCompleted(userId, sessionId);
        AgentLoopState state = checkpoint.map(checkpoints::decode).orElse(null);
        PendingToolBatch pendingBatch = state == null ? null : state.getPendingToolBatch();
        WorkflowSnapshot workflowSnapshot = null;
        PendingQuestion chatQuestion = null;
        if (pendingBatch != null && pendingBatch.isWorkflowPause()) {
            workflowSnapshot = workflowStore.waiting(userId, sessionId).orElse(null);
            if (!matchesWaitingWorkflow(pendingBatch, workflowSnapshot)) {
                state = closeExpiredWorkflowPause(state);
                workflowSnapshot = null;
            }
        } else if (pendingBatch != null) {
            chatQuestion = pendingBatch.pendingQuestion();
        }

        boolean validReply;
        if (workflowSnapshot != null) {
            validReply = workflowSnapshot.pendingQuestion().accepts(questionReply, question);
        } else if (chatQuestion != null) {
            validReply = chatQuestion.accepts(questionReply, question);
        } else {
            validReply = questionReply == null;
        }
        if (!validReply) {
            throw new StaleQuestionReplyException();
        }
        // 创建对话运行轮次
        RunContext runContext = runContexts.create(identity, session, request, questionReply != null);
        if (chatQuestion != null) {
            // 保存已回答的 ask_user 和后续调用，Run 失败时从回答之后重跑。
            checkpoints.put(userId, sessionId, checkpoint.orElseThrow().getRunId(), checkpointAfterChatAnswer(state, question));
        }
        String runId = runContext.runId();
        chatRunPersistenceService.create(userId, runId, sessionId);
        WorkflowSnapshot claimedWorkFlow = workflowSnapshot != null
                ? workflowStore.claim(userId, sessionId, runId, workflowSnapshot,
                        new UserAnswer(questionReply, question, Instant.now().toString()))
                : null;
        // 这个新的消息存入
        historyMessagePersistenceService.append(userId, sessionId, runId, new UserMessage(question));
        if (claimedWorkFlow != null) {
            historyMessagePersistenceService.appendNode(userId, sessionId, runId, claimedWorkFlow.progress(WorkflowNodeStatus.RUNNING, null));
        }
        chatSessionPersistenceService.touch(userId, sessionId);
        return new AcceptedRun(runContext, state, claimedWorkFlow);
    }

    private static AgentLoopState checkpointAfterChatAnswer(AgentLoopState state, String answer) {
        AgentLoopState checkpoint = ConversationTranscript.copyState(state);
        AssistantMessage batch = checkpoint.lastAssistant();
        PendingToolBatch pending = checkpoint.getPendingToolBatch();
        pending.verifyAgainst(batch);
        List<ToolResultPart> receipts = new ArrayList<>(pending.completedReceipts());
        List<AssistantMessage.ToolCall> calls = batch.getToolCalls();
        AssistantMessage.ToolCall askUser = calls.get(receipts.size());
        receipts.add(ConversationTranscript.toolResult(askUser, answer));
        if (receipts.size() < calls.size()) {
            checkpoint.setPendingToolBatch(new PendingToolBatch(null, receipts, pending.allowedToolNames(), pending.origin()));
        } else {
            checkpoint.insertToolResponse(ToolResponseMessage.builder().results(receipts).build());
            checkpoint.setPendingToolBatch(null);
        }
        return checkpoint;
    }

    private static AgentLoopState closeExpiredWorkflowPause(AgentLoopState state) {
        AgentLoopState closed = ConversationTranscript.copyState(state);
        AssistantMessage batch = closed.lastAssistant();
        PendingToolBatch pending = closed.getPendingToolBatch();
        pending.verifyAgainst(batch);
        List<ToolResultPart> receipts = new ArrayList<>(pending.completedReceipts());
        AssistantMessage.ToolCall workflowCall = batch.getToolCalls().get(receipts.size());
        closed.removeToolCallsAfter(workflowCall.id());
        receipts.add(ConversationTranscript.toolResult(workflowCall, "工作流暂停点已失效，无法恢复"));
        closed.insertToolResponse(ToolResponseMessage.builder().results(receipts).build());
        closed.setPendingToolBatch(null);
        return closed;
    }

    @Override
    @Transactional
    public WorkflowSnapshot startWorkflow(AccountIdentity identity, String sessionId, String runId, WorkflowSnapshot initial) {
        if (!sessionId.equals(lockActiveRunAndGetSessionId(identity.userId(), runId))) {
            throw new IllegalStateException("运行与工作流的会话不一致");
        }
        WorkflowSnapshot started = workflowStore.start(identity, sessionId, runId, initial);
        historyMessagePersistenceService.appendNode(identity.userId(), sessionId, runId, started.progress(WorkflowNodeStatus.RUNNING, null));
        return started;
    }

    @Override
    @Transactional
    public WorkflowSnapshot advanceWorkflow(AccountIdentity identity, String runId, WorkflowSnapshot current, WorkflowSnapshot next,
            WorkflowNodeProgress completed) {
        String sessionId = lockActiveRunAndGetSessionId(identity.userId(), runId);
        WorkflowSnapshot saved = workflowStore.advance(identity, runId, current, next);
        historyMessagePersistenceService.appendNode(identity.userId(), sessionId, runId, completed);
        historyMessagePersistenceService.appendNode(identity.userId(), sessionId, runId, saved.progress(WorkflowNodeStatus.RUNNING, null));
        return saved;
    }

    @Override
    @Transactional
    public void completeWorkflow(AccountIdentity identity, String runId, WorkflowSnapshot current, WorkflowSnapshot next,
            WorkflowNodeProgress completed) {
        if (next.pendingQuestion() != null || !WorkflowGraph.END.equals(next.nodeId())) {
            throw new IllegalArgumentException("工作流尚未到达结束节点");
        }
        String sessionId = lockActiveRunAndGetSessionId(identity.userId(), runId);
        workflowStore.finish(identity, runId, current, next);
        historyMessagePersistenceService.appendNode(identity.userId(), sessionId, runId, completed);
    }

    @Override
    @Transactional
    public void appendCompression(AccountIdentity identity, String runId, int iteration, ContextCompression compression) {
        UUID userId = identity.userId();
        String sessionId = lockActiveRunAndGetSessionId(userId, runId);
        historyMessagePersistenceService.appendCompression(userId, sessionId, runId, iteration, compression);
    }

    @Override
    @Transactional
    public void appendAssistant(AccountIdentity identity, String runId, int messageSequence, int modelIteration, AssistantMessage message) {
        UUID userId = identity.userId();
        String sessionId = lockActiveRunAndGetSessionId(userId, runId);
        appendAssistantMessage(userId, sessionId, runId, messageSequence, modelIteration, message, false);
    }

    @Override
    @Transactional
    public void appendToolResult(AccountIdentity identity, String runId, int messageSequence, int modelIteration, int assistantMessageSequence,
            ToolResultPart result, long durationMs) {
        UUID userId = identity.userId();
        String sessionId = lockActiveRunAndGetSessionId(userId, runId);
        historyMessagePersistenceService.append(userId, sessionId, runId, HistoryMessages.restoreToolReceipt(
                messageSequence, modelIteration, assistantMessageSequence, result, durationMs));
    }

    @Override
    @Transactional
    public void finishCompleted(AccountIdentity identity, String runId, int messageSequence, int modelIteration,
            AgentLoopState state, AssistantMessage answer, WorkflowPauseCommit workflowPause) {
        UUID userId = identity.userId();
        String sessionId = lockActiveRunAndGetSessionId(userId, runId);
        if (workflowPause != null) {
            if (workflowPause.next().pendingQuestion() == null) {
                throw new IllegalArgumentException("工作流尚未到达等待点");
            }
            // 工作流暂停态与主对话断点、公开回复、Run COMPLETED 在同一事务内原子提交。
            workflowStore.finish(identity, runId, workflowPause.current(), workflowPause.next());
            historyMessagePersistenceService.appendNode(userId, sessionId, runId,
                    workflowPause.next().progress(WorkflowNodeStatus.WAITING, null));
        }
        appendAssistantMessage(userId, sessionId, runId, messageSequence, modelIteration, answer, false);
        checkpoints.put(userId, sessionId, runId, state);
        finishRun(userId, sessionId, runId, ConversationRunStatus.COMPLETED, null);
    }

    @Override
    @Transactional
    public void finishIncomplete(AccountIdentity identity, String runId, ConversationRunStatus status, String note,
            int messageSequence, int modelIteration, AssistantMessage partialMessage) {
        UUID userId = identity.userId();
        if (status == ConversationRunStatus.RUNNING || status == ConversationRunStatus.COMPLETED) {
            throw new IllegalArgumentException("必须提交未完成运行的终态");
        }
        String sessionId = lockActiveRunAndGetSessionId(userId, runId);
        if (partialMessage != null) {
            appendAssistantMessage(userId, sessionId, runId, messageSequence, modelIteration, partialMessage, true);
        }
        workflowStore.finishIncomplete(userId, runId, status);
        finishRun(userId, sessionId, runId, status, note);
    }

    private void finishRun(UUID userId, String sessionId, String runId, ConversationRunStatus status, String note) {
        if (!chatRunPersistenceService.finish(userId, runId, status, note)) throw new IllegalStateException("运行已结束");
        chatSessionPersistenceService.touch(userId, sessionId);
    }

    /** 工具范围校验发生在恢复副作用前：归还原待答现场，只将本次 Run 标记失败。 */
    @Override
    @Transactional
    public void rejectWorkflowResume(AccountIdentity identity, String runId, WorkflowSnapshot current, String note) {
        String sessionId = lockActiveRunAndGetSessionId(identity.userId(), runId);
        WorkflowSnapshot waiting = current.withPendingAnswer(null);
        if (waiting.pendingQuestion() == null) throw new IllegalStateException("待归还的工作流没有待答问题");
        workflowStore.finish(identity, runId, current, waiting);
        historyMessagePersistenceService.appendNode(identity.userId(), sessionId, runId, waiting.progress(WorkflowNodeStatus.WAITING, null));
        finishRun(identity.userId(), sessionId, runId, ConversationRunStatus.FAILED, note);
    }

    public List<ConversationSummary> recent(AccountIdentity identity) {
        UUID userId = identity.userId();
        return chatSessionPersistenceService.recent(userId).stream().map(PostgresConversationStore::summary).toList();
    }

    static boolean matchesWaitingWorkflow(PendingToolBatch batch, WorkflowSnapshot waiting) {
        return waiting != null && batch.fromWorkflowInstanceId().equals(waiting.instanceId())
                && waiting.pendingQuestion() != null;
    }

    // PostgreSQL 只读 REPEATABLE_READ 以单次 MVCC 快照保证多表读取一致，同时避免 SERIALIZABLE 谓词锁与 40001 冲突。
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Optional<ConversationHistoryView> getConversationHistoryView(AccountIdentity identity, String sessionId) {
        UUID userId = identity.userId();
        return Optional.ofNullable(chatSessionPersistenceService.find(userId, sessionId))
                .map(session -> {
                    AgentLoopState latest = checkpoints.getLatestCompleted(userId, sessionId).map(checkpoints::decode).orElse(null);
                    PendingToolBatch pendingBatch = latest == null ? null : latest.getPendingToolBatch();
                    PendingQuestion pendingQuestion = null;
                    if (pendingBatch != null && pendingBatch.isWorkflowPause()) {
                        WorkflowSnapshot waiting = workflowStore.findWaiting(userId, sessionId).orElse(null);
                        if (matchesWaitingWorkflow(pendingBatch, waiting)) {
                            pendingQuestion = waiting.pendingQuestion();
                        }
                    } else if (pendingBatch != null) {
                        pendingQuestion = pendingBatch.pendingQuestion();
                    }
                    String pendingToolCallId = pendingQuestion == null ? null
                            : latest.lastAssistant().getToolCalls().get(pendingBatch.completedReceipts().size()).id();
                    String pendingToolOriginRunId = pendingQuestion == null ? null : pendingBatch.origin().runId();
                    return new ConversationHistoryView(summary(session), readRuns(userId, sessionId),
                            pendingQuestion, pendingToolCallId, pendingToolOriginRunId, odsBindings.view(session));
                });
    }

    public void rename(AccountIdentity identity, String sessionId, String title) {
        if (!chatSessionPersistenceService.rename(identity.userId(), sessionId, title)) {
            throw new AccountException(404, "NOT_FOUND", "会话不存在");
        }
    }

    @Transactional
    public void clear(AccountIdentity identity, String sessionId) {
        UUID userId = identity.userId();
        lockAccount(userId);
        if (!chatSessionPersistenceService.lock(userId, sessionId)) throw new AccountException(404, "NOT_FOUND", "会话不存在");
        if (chatRunPersistenceService.hasActive(userId, sessionId)) throw new ActiveConversationRunException();
        if (gitChangeSetPersistenceService.hasSubmitting(userId, sessionId)) {
            throw new AccountException(409, "COMMIT_PENDING", "提交结果尚未确认");
        }
        chatSessionPersistenceService.delete(userId, sessionId);
    }

    @Transactional
    public void interruptActive() {
        // 单实例冷启动：中断上次进程遗留的 RUNNING 实例与 Run；WAITING 工作流已随 COMPLETED 原子提交，直接保留。
        workflowStore.interruptActive();
        chatRunPersistenceService.interruptActive(ConversationRun.RESTART_NOTE);
    }

    private void appendAssistantMessage(UUID userId, String sessionId, String runId, int messageSequence, int modelIteration,
            AssistantMessage message, boolean partial) {
        List<String> reasoningTexts = new ArrayList<>();
        for (MessagePart part : message.getParts()) {
            if (part instanceof ReasoningPart reasoning) {
                String visible = StringUtils.hasLength(reasoning.text()) ? reasoning.text() : reasoning.summary();
                if (StringUtils.hasLength(visible)) {
                    reasoningTexts.add(visible);
                }
            }
        }
        historyMessagePersistenceService.append(userId, sessionId, runId, HistoryMessages.restoreAssistant(
                messageSequence, modelIteration, reasoningTexts, message.getText(), message.getToolCalls(), partial));
    }

    private List<ConversationRun> readRuns(UUID userId, String sessionId) {
        Map<String, List<ConversationHistoryEvent>> events = historyMessagePersistenceService.eventsByRun(userId, sessionId);
        List<ChatRunEntity> runs = chatRunPersistenceService.forSession(userId, sessionId);
        appendLegacyWorkflowOutputs(userId, sessionId, runs, events);
        return runs.stream().map(row -> new ConversationRun(row.getRunId(), ConversationRunStatus.valueOf(row.getRunStatus()),
                row.getStatusNote(), List.copyOf(events.getOrDefault(row.getRunId(), List.of())))).toList();
    }

    /** 只有完全没有节点事件的旧实例，才在最后一轮补充它仍然保存的结果。 */
    private void appendLegacyWorkflowOutputs(UUID userId, String sessionId, List<ChatRunEntity> runs,
            Map<String, List<ConversationHistoryEvent>> events) {
        Map<String, String> lastRunByInstance = new LinkedHashMap<>();
        for (ChatRunEntity row : runs) {
            if (row.getWorkflowInstanceId() != null) lastRunByInstance.put(row.getWorkflowInstanceId(), row.getRunId());
        }
        for (List<ConversationHistoryEvent> run : events.values()) {
            for (ConversationHistoryEvent event : run) {
                if (event.node() != null) lastRunByInstance.remove(event.node().instanceId());
            }
        }
        if (lastRunByInstance.isEmpty()) return;
        workflowStore.completedSnapshots(userId, sessionId, lastRunByInstance.keySet()).forEach((id, snapshot) -> {
            if (DbtModelingWorkflow.NAME.equals(snapshot.workflowName())) {
                List<ConversationHistoryEvent> run = events.get(lastRunByInstance.get(id));
                DbtModelingWorkflow.savedOutputs(snapshot).forEach(node -> run.add(new ConversationHistoryEvent(null, node)));
            }
        });
    }

    private String lockActiveRunAndGetSessionId(UUID userId, String runId) {
        String sessionId = chatRunPersistenceService.lockActive(userId, runId);
        if (sessionId == null) throw new IllegalStateException("运行不存在或已结束");
        return sessionId;
    }

    private void lockAccount(UUID userId) {
        if (!userAccountPersistenceService.lock(userId)) throw new AccountException(404, "NOT_FOUND", "未找到请求的资源。");
    }

    private static ConversationSummary summary(ChatSessionEntity row) {
        return new ConversationSummary(row.getSessionId(), row.getTitle(), row.getUpdatedAt(), row.gitSelection());
    }
}
