package com.dataagent.app;

import com.dataagent.app.ods.OdsBindingService;
import com.dataagent.app.workflow.DbtModelingWorkflow;
import com.dataagent.model.account.AccountException;
import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.agent.AcceptedRun;
import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.agent.ContextCompression;
import com.dataagent.model.agent.RunContext;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.chat.QuestionReply;
import com.dataagent.model.chat.UserAnswer;
import com.dataagent.model.exception.ActiveConversationRunException;
import com.dataagent.model.exception.StaleQuestionReplyException;
import com.dataagent.model.git.GitRepositoryBranch;
import com.dataagent.model.ods.OdsBinding;
import com.dataagent.model.ods.OdsSelection;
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
import com.dataagent.tool.git.GitToolContext;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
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
    /** 登记每次提问，锁定活动运行并提交终态。 */
    private final ChatRunPersistenceService chatRunPersistenceService;
    private final HistoryMessagePersistenceService historyMessagePersistenceService;
    private final ChatCheckpointPersistenceService checkpoints;
    private final WorkflowInstancePersistenceService workflowStore;
    private final UserAccountPersistenceService userAccountPersistenceService;
    private final GitChangeSetPersistenceService gitChangeSetPersistenceService;

    @Transactional
    public AcceptedRun begin(AccountIdentity identity, String sessionId, UserMessage question, QuestionReply questionReply,
            Map<String, Object> toolContext) {
        return begin(identity, sessionId, question, questionReply, null, toolContext);
    }

    @Transactional
    public AcceptedRun begin(AccountIdentity identity, String sessionId, UserMessage question, QuestionReply questionReply,
            OdsSelection requested, Map<String, Object> toolContext) {
        UUID userId = identity.userId();
        lockAccount(userId);
        // 标题只在会话创建时用作初值；恢复用账号和会话 ID，不用标题。
        chatSessionPersistenceService.createIfAbsent(userId, sessionId, ConversationSummary.titleFrom(question.getText()));
        ChatSessionEntity session = chatSessionPersistenceService.lockAndGet(userId, sessionId);
        if (session == null) {
            throw new AccountException(404, "NOT_FOUND", "会话不存在");
        }
        if (chatRunPersistenceService.hasActive(userId, sessionId)) {
            throw new ActiveConversationRunException();
        }
        Optional<ChatCheckpointEntity> checkpoint = checkpoints.getLatestCompleted(userId, sessionId);
        AgentLoopState state = checkpoint.map(checkpoints::decode).orElse(null);
        WorkflowSnapshot waiting = workflowStore.waiting(userId, sessionId).orElse(null);
        PendingToolBatch pendingBatch = state == null ? null : state.getPendingToolBatch();
        if (pendingBatch != null && pendingBatch.isWorkflowPause() && !matchesWaitingWorkflow(pendingBatch, waiting)) {
            state = closeClaimedQuestion(state, null);
            pendingBatch = null;
        }
        PendingQuestion pending = pendingBatch == null ? null : pendingBatch.pendingQuestion();
        if (pending == null ? questionReply != null : !pending.accepts(questionReply, question.getText())) {
            throw new StaleQuestionReplyException();
        }
        OdsBinding binding = odsBindings.bind(userId, sessionId, requested, pending != null);
        Map<String, Object> turn = new HashMap<>(toolContext);
        bindGit(session, turn);
        if (binding != null) turn.put(OdsBinding.CONTEXT_KEY, binding);
        if (pendingBatch != null && !pendingBatch.isWorkflowPause()) {
            // 普通 ask_user 领取后原位更新本会话唯一快照，防止本次 Run 失败后旧问题被重放。
            checkpoints.put(userId, sessionId, checkpoint.orElseThrow().getRunId(), closeClaimedQuestion(state, question.getText()));
        }
        String runId = UUID.randomUUID().toString();
        chatRunPersistenceService.create(userId, runId, sessionId);
        WorkflowSnapshot claimed = pendingBatch != null && pendingBatch.isWorkflowPause()
                ? workflowStore.claim(userId, sessionId, runId, waiting,
                        new UserAnswer(questionReply, question.getText(), Instant.now().toString()))
                : null;
        historyMessagePersistenceService.append(userId, sessionId, runId, new UserMessage(question.getText()));
        if (claimed != null) {
            historyMessagePersistenceService.appendNode(userId, sessionId, runId, claimed.progress(WorkflowNodeStatus.RUNNING, null));
        }
        chatSessionPersistenceService.touch(userId, sessionId);
        return new AcceptedRun(new RunContext(identity, sessionId, runId, Map.copyOf(turn)), state, claimed);
    }

    private void bindGit(ChatSessionEntity session, Map<String, Object> turn) {
        GitRepositoryBranch bound = session.gitSelection();
        GitRepositoryBranch requested = GitToolContext.boundBranch(turn);
        AccountToolContext account = (AccountToolContext) turn.get(AccountToolContext.TOOL_CONTEXT_KEY);
        if (bound != null) {
            if (requested != null && !bound.equals(requested)) {
                throw new AccountException(409, "GIT_BRANCH_CONFLICT", "当前会话已绑定分支 " + bound.branchName() + "，切换分支请新建对话。");
            }
            if (!bound.repositoryName().equals(account.repositoryName())) {
                throw new AccountException(409, "REPOSITORY_MISMATCH", "当前会话绑定的仓库与账号设置不一致，请新建对话。");
            }
            GitToolContext.bindBranch(turn, bound);
            return;
        }
        GitRepositoryBranch choice = requested;
        if (choice == null) {
            if (account.repositoryName() == null || account.repositoryName().isBlank()) return;
            choice = new GitRepositoryBranch(account.repositoryName(), GitToolContext.DEFAULT_BRANCH);
        } else if (!choice.repositoryName().equals(account.repositoryName())) {
            throw new AccountException(409, "REPOSITORY_MISMATCH", "当前会话绑定的仓库与账号设置不一致，请新建对话。");
        }
        if (!chatSessionPersistenceService.bindGit(session.getUserId(), session.getSessionId(), choice)) {
            throw new AccountException(409, "GIT_BRANCH_CONFLICT", "当前会话分支状态已变化，请刷新后重试。");
        }
        GitToolContext.bindBranch(turn, choice);
    }

    private static AgentLoopState closeClaimedQuestion(AgentLoopState state, String answer) {
        AgentLoopState claimed = ConversationTranscript.copyState(state);
        AssistantMessage batch = claimed.lastAssistant();
        PendingToolBatch pending = claimed.getPendingToolBatch();
        pending.verifyAgainst(batch);
        List<ToolResultPart> receipts = new ArrayList<>(pending.completedReceipts());
        List<AssistantMessage.ToolCall> calls = batch.getToolCalls();
        for (AssistantMessage.ToolCall call : calls.subList(receipts.size(), calls.size())) {
            boolean answered = answer != null && !pending.isWorkflowPause()
                    && call.id().equals(pending.pendingQuestion().toolCallId());
            receipts.add(ConversationTranscript.toolResult(call, answered
                    ? answer : "执行结果未确认，不自动重试"));
        }
        claimed.insertToolResponse(ToolResponseMessage.builder().results(receipts).build());
        claimed.setPendingToolBatch(null);
        return claimed;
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

    /** 校验主对话断点记录的工作流实例与问题 ID 是否与库中 WAITING 实例严格一致。 */
    static boolean matchesWaitingWorkflow(PendingToolBatch pendingBatch, WorkflowSnapshot waiting) {
        return waiting != null
                && pendingBatch.workflowInstanceId().equals(waiting.instanceId())
                && waiting.pendingQuestion() != null
                && waiting.pendingQuestion().toolCallId().equals(pendingBatch.pendingQuestion().toolCallId());
    }

    // PostgreSQL 只读 REPEATABLE_READ 以单次 MVCC 快照保证多表读取一致，同时避免 SERIALIZABLE 谓词锁与 40001 冲突。
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Optional<ConversationHistoryView> getConversationHistoryView(AccountIdentity identity, String sessionId) {
        UUID userId = identity.userId();
        return Optional.ofNullable(chatSessionPersistenceService.find(userId, sessionId))
                .map(session -> {
                    AgentLoopState latest = checkpoints.getLatestCompleted(userId, sessionId).map(checkpoints::decode).orElse(null);
                    PendingToolBatch pendingBatch = latest == null ? null : latest.getPendingToolBatch();
                    if (pendingBatch != null && pendingBatch.isWorkflowPause()
                            && !matchesWaitingWorkflow(pendingBatch, workflowStore.findWaiting(userId, sessionId).orElse(null))) {
                        return new ConversationHistoryView(summary(session), readRuns(userId, sessionId), null, null, null,
                                odsBindings.view(session));
                    }
                    PendingQuestion pendingQuestion = pendingBatch == null ? null : pendingBatch.pendingQuestion();
                    String pendingToolCallId = pendingBatch == null ? null
                            : latest.lastAssistant().getToolCalls().get(pendingBatch.completedReceipts().size()).id();
                    String pendingToolOriginRunId = pendingBatch == null ? null : pendingBatch.origin().runId();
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
