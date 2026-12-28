package com.dataagent.app;

import com.dataagent.persistence.entity.WorkflowInstanceEntity;
import com.dataagent.persistence.entity.ChatRunEntity;

import com.dataagent.runtime.plan.PlanState;
import com.dataagent.runtime.plan.PlanRules;
import com.dataagent.model.plan.PlanFeedback;

import com.dataagent.model.plan.ExecutionPlan;

import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.AgentState;
import com.dataagent.model.chat.UserAnswer;
import com.dataagent.persistence.entity.ChatCheckpointEntity;
import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.persistence.service.WorkflowInstanceStore;
import com.dataagent.runtime.agent.RunExecution;
import com.dataagent.runtime.workflow.WorkflowGraph;
import com.dataagent.model.persistence.ConversationRun;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.persistence.ConversationHistoryView;
import com.dataagent.model.persistence.ConversationSummary;
import com.dataagent.model.exception.ActiveConversationRunException;
import com.dataagent.persistence.service.ChatCheckpointPersistenceService;
import com.dataagent.runtime.persistence.ConversationStore;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.HashMap;
import com.dataagent.model.ods.OdsSelection;
import com.dataagent.model.ods.OdsBinding;
import com.dataagent.app.ods.OdsBindingService;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.time.Instant;
import java.util.function.Consumer;

import com.dataagent.model.account.AccountException;
import com.dataagent.persistence.service.HistoryMessages;
import com.dataagent.runtime.helper.ConversationTranscript;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.chat.QuestionReply;
import com.dataagent.model.exception.StaleQuestionReplyException;
import com.dataagent.persistence.entity.ChatSessionEntity;
import com.dataagent.persistence.service.ChatRunPersistenceService;
import com.dataagent.persistence.service.ChatSessionPersistenceService;
import com.dataagent.persistence.service.GitChangeSetPersistenceService;
import com.dataagent.persistence.service.HistoryMessagePersistenceService;
import com.dataagent.persistence.service.UserAccountPersistenceService;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.part.MessagePart;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.util.StringUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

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
    private final WorkflowInstanceStore workflowStore;
    private final UserAccountPersistenceService userAccountPersistenceService;
    private final GitChangeSetPersistenceService gitChangeSetPersistenceService;

    // 返回的 Run 在异步线程中仍通过 Spring 代理写入，各次写入独立开启事务。
    private final ObjectProvider<ConversationStore> transactionalStore;

    @Transactional
    public RunExecution begin(AccountIdentity identity, String sessionId, UserMessage question, QuestionReply questionReply,
            Map<String, Object> toolContext, Consumer<AgentEvent> events) {
        return begin(identity, sessionId, question, questionReply, null, toolContext, events);
    }

    @Transactional
    public RunExecution begin(AccountIdentity identity, String sessionId, UserMessage question, QuestionReply questionReply,
            OdsSelection requested, Map<String, Object> toolContext, Consumer<AgentEvent> events) {
        UUID userId = identity.userId();
        lockAccount(userId);
        // 标题只在会话创建时用作初值；恢复用账号和会话 ID，不用标题。
        chatSessionPersistenceService.createIfAbsent(userId, sessionId, ConversationSummary.titleFrom(question.getText()));
        if (!chatSessionPersistenceService.lock(userId, sessionId)) throw new AccountException(404, "NOT_FOUND", "会话不存在");
        if (chatRunPersistenceService.hasActive(userId, sessionId)) throw new ActiveConversationRunException();
        // 同一会话的活动 Run 已在前面拒绝；恢复从最近已提交的主对话快照开始。
        Optional<ChatCheckpointEntity> checkpoint = checkpoints.getLatestCompleted(userId, sessionId);
        AgentState state = checkpoint.map(checkpoints::decode).orElse(null);
        // 行锁查询当前会话处于 WAITING 态的工作流实例（防止并发两个回复同时领取执行权）。
        WorkflowSnapshot waiting = workflowStore.waiting(userId, sessionId).orElse(null);
        // 读取主对话快照中挂起的工具批次断点（可能是普通 ask_user 或 startWorkFlow）。
        PendingToolBatch pendingBatch = state == null ? null : state.getPendingToolBatch();
        if (pendingBatch != null && pendingBatch.isWorkflowPause() && !matchesWaitingWorkflow(pendingBatch, waiting)) {
            // 上一轮在工作流已结束、失败或断点失配后异常中断：用兜底回执关闭残留的工作流断点，避免阻断用户新提问。
            state = closeClaimedQuestion(state, null);
            pendingBatch = null;
        }
        // 统一从主对话断点取出当前待答问题，校验前端提交的 QuestionReply 与正文是否合法。
        PendingQuestion pending = pendingBatch == null ? null : pendingBatch.pendingQuestion();
        if (pending == null ? questionReply != null : !pending.accepts(questionReply, question.getText())) {
            throw new StaleQuestionReplyException();
        }
        if (state != null && pendingBatch == null) PlanState.clear(state);
        ExecutionPlan plan = state == null ? null : PlanState.current(state);
        // 计划结束后普通问题也可能复用调用 ID，不能领取带旧计划轮次的答复。
        String waitingRunId = plan == null ? null : checkpoint.orElseThrow().getRunId();
        if (pending != null && !Objects.equals(waitingRunId, questionReply.waitingRunId())) {
            throw new StaleQuestionReplyException();
        }
        OdsBinding binding = odsBindings.bind(userId, sessionId, requested, pending != null);
        Map<String, Object> turn = new HashMap<>(toolContext);
        if (binding != null) turn.put(OdsBinding.CONTEXT_KEY, binding);
        if (pendingBatch != null && !pendingBatch.isWorkflowPause()) {
            // 普通 ask_user 领取后立即落盘收尾快照，防止本次 Run 失败后旧问题被重放；工作流暂停由 workflowStore 状态机防重放。
            checkpoints.put(userId, sessionId, checkpoint.orElseThrow().getRunId(), closeClaimedQuestion(state, question.getText()));
        }
        // 创建本次受理的新 Run 记录。
        String runId = UUID.randomUUID().toString();
        chatRunPersistenceService.create(userId, runId, sessionId);
        // 若本次是恢复挂起的工作流：在同一受理事务内将 WAITING 工作流领取为 RUNNING 并写入本次 UserAnswer。
        WorkflowSnapshot claimed = pendingBatch != null && pendingBatch.isWorkflowPause()
                ? workflowStore.claim(userId, sessionId, runId, waiting,
                        new UserAnswer(questionReply, question.getText(), Instant.now().toString()))
                : null;
        if (plan != null) {
            ExecutionPlan latest = chatRunPersistenceService.latestPlan(userId, sessionId, plan.planId());
            ExecutionPlan resumed = PlanRules.resume(plan, latest.version());
            PlanState.put(state, resumed);
            if (claimed != null) {
                // 审阅正文附带完整修改集，主计划只需审阅问题、动作和用户原话。
                String prompt = "review".equals(pending.questionKind())
                        ? pending.questionText().lines().findFirst().orElseThrow() : pending.questionText();
                PlanState.remember(state, new PlanFeedback(prompt, questionReply.selectedAction(), question.getText()));
            }
            chatRunPersistenceService.savePlan(userId, sessionId, runId, resumed);
        }
        // 将本轮用户发言写入公开历史表并刷新会话活跃时间。
        historyMessagePersistenceService.append(userId, sessionId, runId, new UserMessage(question.getText()));
        chatSessionPersistenceService.touch(userId, sessionId);
        // 内存中保留领取前的原始断点 state 与已领取快照 claimed；RunState 初始保持 inWorkflow() == false。
        return new RunExecution(identity, sessionId, runId, Map.copyOf(turn), events, transactionalStore.getObject(), state, claimed);
    }

    private static AgentState closeClaimedQuestion(AgentState state, String answer) {
        AgentState claimed = ConversationTranscript.copyState(state);
        AssistantMessage batch = claimed.lastAssistant();
        PendingToolBatch pending = claimed.getPendingToolBatch();
        pending.verifyAgainst(batch);
        List<ToolResultPart> receipts = new ArrayList<>(pending.completedReceipts());
        List<AssistantMessage.ToolCall> calls = batch.getToolCalls();
        // 备用快照补齐模型协议：普通 ask_user 写入用户答复，工作流调用与尾部未执行工具统一标为“结果未确认”。
        for (AssistantMessage.ToolCall call : calls.subList(receipts.size(), calls.size())) {
            boolean answered = answer != null && !pending.isWorkflowPause()
                    && call.id().equals(pending.pendingQuestion().toolCallId());
            receipts.add(ConversationTranscript.toolResult(call, answered
                    ? answer : "执行结果未确认，不自动重试"));
        }
        claimed.insertToolResponse(ToolResponseMessage.builder().results(receipts).build());
        claimed.setPendingToolBatch(null);
        PlanState.clear(claimed);
        return claimed;
    }

    @Override
    @Transactional
    public WorkflowSnapshot startWorkflow(AccountIdentity identity, String sessionId, String runId, WorkflowSnapshot initial) {
        // 校验当前 Run 仍处于活动态且归属目标会话后，创建 RUNNING 态工作流实例（不写假回执）。
        if (!sessionId.equals(lockActiveRunAndGetSessionId(identity.userId(), runId))) {
            throw new IllegalStateException("运行与工作流的会话不一致");
        }
        return workflowStore.start(identity, sessionId, runId, initial);
    }

    @Override
    @Transactional
    public WorkflowSnapshot advanceWorkflow(AccountIdentity identity, String runId, WorkflowSnapshot current, WorkflowSnapshot next) {
        // 锁定活动 Run 后按乐观锁推进工作流到下一个节点的 RUNNING 快照。
        lockActiveRunAndGetSessionId(identity.userId(), runId);
        return workflowStore.advance(identity, runId, current, next);
    }

    @Override
    @Transactional
    public void pauseWorkflow(AccountIdentity identity, String runId, WorkflowSnapshot current, WorkflowSnapshot next) {
        // 工作流中途需要人工交互：仅将工作流实例提交为 WAITING，Run 终态留给 ChatRuntime 落盘主对话断点后统一提交。
        if (next.pendingQuestion() == null) {
            throw new IllegalArgumentException("工作流尚未到达等待点");
        }
        lockActiveRunAndGetSessionId(identity.userId(), runId);
        workflowStore.finish(identity, runId, current, next);
    }

    @Override
    @Transactional
    public void completeWorkflow(AccountIdentity identity, String runId, WorkflowSnapshot current, WorkflowSnapshot next) {
        // 工作流到达 END：先独立提交工作流为 COMPLETED，确保后续主 Agent 汇总即使失败也不会把已完成的工作流回退。
        if (next.pendingQuestion() != null || !WorkflowGraph.END.equals(next.nodeId())) {
            throw new IllegalArgumentException("工作流尚未到达结束节点");
        }
        lockActiveRunAndGetSessionId(identity.userId(), runId);
        workflowStore.finish(identity, runId, current, next);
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
            ToolResultPart result, long durationMs, ExecutionPlan progress) {
        UUID userId = identity.userId();
        String sessionId = lockActiveRunAndGetSessionId(userId, runId);
        // 回执写在当前执行 Run 下，关联字段可以指回之前 Run 的调用消息。
        historyMessagePersistenceService.append(userId, sessionId, runId, HistoryMessages.restoreToolReceipt(
                messageSequence, modelIteration, assistantMessageSequence, result, durationMs));
        if (progress != null) chatRunPersistenceService.savePlan(userId, sessionId, runId, progress);
    }

    @Override
    @Transactional
    public void finishCompleted(AccountIdentity identity, String runId, int messageSequence, int modelIteration,
            AgentState state, AssistantMessage answer, ExecutionPlan progress) {
        UUID userId = identity.userId();
        String sessionId = lockActiveRunAndGetSessionId(userId, runId);
        appendAssistantMessage(userId, sessionId, runId, messageSequence, modelIteration, answer, false);
        // 普通聊天最后的回复、快照和成功终态需要同时提交。
        checkpoints.put(userId, sessionId, runId, state);
        if (progress != null) chatRunPersistenceService.savePlan(userId, sessionId, runId, progress);
        finishRun(userId, sessionId, runId, ConversationRunStatus.COMPLETED, null);
    }

    @Override
    @Transactional
    public void finishIncomplete(AccountIdentity identity, String runId, ConversationRunStatus status, String note,
            int messageSequence, int modelIteration, AssistantMessage partialMessage, ExecutionPlan progress) {
        UUID userId = identity.userId();
        if (status == ConversationRunStatus.RUNNING || status == ConversationRunStatus.COMPLETED) {
            throw new IllegalArgumentException("必须提交未完成运行的终态");
        }
        String sessionId = lockActiveRunAndGetSessionId(userId, runId);
        if (partialMessage != null) {
            appendAssistantMessage(userId, sessionId, runId, messageSequence, modelIteration, partialMessage, true);
        }
        // 失败只记录状态和可见正文，不把未完成的消息覆盖为新的可恢复快照。
        workflowStore.finishIncomplete(userId, runId, status);
        if (progress != null) chatRunPersistenceService.savePlan(userId, sessionId, runId, progress);
        finishRun(userId, sessionId, runId, status, note);
    }

    private void finishRun(UUID userId, String sessionId, String runId, ConversationRunStatus status, String note) {
        if (!chatRunPersistenceService.finish(userId, runId, status, note)) throw new IllegalStateException("运行已结束");
        chatSessionPersistenceService.touch(userId, sessionId);
    }

    /** 工具范围校验发生在恢复副作用前：归还原待答现场，只将本次 Run 标记失败。 */
    @Transactional
    public void rejectWorkflowResume(AccountIdentity identity, String runId, WorkflowSnapshot current, String note, ExecutionPlan progress) {
        String sessionId = lockActiveRunAndGetSessionId(identity.userId(), runId);
        // 归还的是原节点的等待快照，清掉这次领取的答复后可重新回答。
        WorkflowSnapshot waiting = current.withAnswer(null);
        if (waiting.pendingQuestion() == null) throw new IllegalStateException("待归还的工作流没有待答问题");
        workflowStore.finish(identity, runId, current, waiting);
        if (progress != null) chatRunPersistenceService.savePlan(identity.userId(), sessionId, runId, progress);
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

    @Transactional(readOnly = true, isolation = Isolation.SERIALIZABLE)
    public Optional<ConversationHistoryView> getConversationHistoryView(AccountIdentity identity, String sessionId) {
        UUID userId = identity.userId();
        return Optional.ofNullable(chatSessionPersistenceService.find(userId, sessionId))
                .map(session -> {
                    // 读取最近一次成功提交的主对话快照，从中提取待答问题与挂起的父工具调用锚点。
                    AgentState latest = checkpoints.getLatestCompleted(userId, sessionId).map(checkpoints::decode).orElse(null);
                    PendingToolBatch pendingBatch = latest == null ? null : latest.getPendingToolBatch();
                    if (pendingBatch != null && pendingBatch.isWorkflowPause()
                            // 只读事务必须调用无锁 findWaiting，确认对应工作流仍处于 WAITING 且问题 ID 一致；否则不展示过期问题。
                            && !matchesWaitingWorkflow(pendingBatch, workflowStore.findWaiting(userId, sessionId).orElse(null))) {
                        return new ConversationHistoryView(summary(session), readRuns(userId, sessionId), null, null, null,
                                odsBindings.view(session));
                    }
                    // 透出前端展示所需的待答问题、暂停中的父工具调用 ID（如 startWorkFlow）及其原始发起 Run ID。
                    PendingQuestion pendingQuestion = pendingBatch == null ? null : pendingBatch.pendingQuestion();
                    String pendingToolCallId = pendingBatch == null ? null
                            : latest.lastAssistant().getToolCalls().get(pendingBatch.completedReceipts().size()).id();
                    String pendingToolOriginRunId = pendingBatch == null ? null : pendingBatch.originRunId();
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
        // 单实例冷启动：上一个进程留下的活动 Run 不会自动重放。
        for (ChatRunEntity run : chatRunPersistenceService.activeWithPlan()) {
            chatRunPersistenceService.savePlan(run.getUserId(), run.getSessionId(), run.getRunId(),
                    PlanRules.stop(chatRunPersistenceService.readPlan(run)));
        }
        workflowStore.interruptActive();
        chatRunPersistenceService.interruptActive(ConversationRun.RESTART_NOTE);
        for (WorkflowInstanceEntity row : workflowStore.waitingWithAbnormalOwner()) {
            ChatRunEntity owner = chatRunPersistenceService.getById(row.getOwnerRunId());
            // 新等待尚未随 Run 结束提交。旧断点即使复用同一个问题 ID，也不能领取这次等待。
            if (ConversationRunStatus.INTERRUPTED.name().equals(owner.getRunStatus()) || !hasMatchingCheckpoint(row)) {
                workflowStore.interruptWaiting(row.getUserId(), row.getWorkflowInstanceId(), row.getInstanceVersion());
            }
        }
    }

    private boolean hasMatchingCheckpoint(WorkflowInstanceEntity row) {
        PendingToolBatch pending = checkpoints.getLatestCompleted(row.getUserId(), row.getSessionId())
                .map(checkpoints::decode).map(AgentState::getPendingToolBatch).orElse(null);
        return pending != null && pending.isWorkflowPause() && matchesWaitingWorkflow(pending,
                workflowStore.findWaiting(row.getUserId(), row.getSessionId()).orElse(null));
    }

    private void appendAssistantMessage(UUID userId, String sessionId, String runId, int messageSequence, int modelIteration,
            AssistantMessage message, boolean partial) {
        // 历史只保存公开思考文本、正文与工具请求，供应商载荷和内部元数据不落库。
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
        // 聊天历史从公开消息表组装，不序列化或返回内部恢复快照。
        Map<String, List<Message>> messagesByRunId = historyMessagePersistenceService.messagesByRun(userId, sessionId);
        return chatRunPersistenceService.forSession(userId, sessionId).stream().map(row -> new ConversationRun(row.getRunId(), ConversationRunStatus.valueOf(row.getRunStatus()),
                row.getStatusNote(), List.copyOf(messagesByRunId.getOrDefault(row.getRunId(), List.of())),
                chatRunPersistenceService.readPlan(row))).toList();
    }

    private String lockActiveRunAndGetSessionId(UUID userId, String runId) {
        // 只有仍在运行且属于当前账号的 Run 可以继续写入。
        String sessionId = chatRunPersistenceService.lockActive(userId, runId);
        if (sessionId == null) throw new IllegalStateException("运行不存在或已结束");
        return sessionId;
    }

    private void lockAccount(UUID userId) {
        if (!userAccountPersistenceService.lock(userId)) throw new AccountException(404, "NOT_FOUND", "未找到请求的资源。");
    }

    private static ConversationSummary summary(ChatSessionEntity row) {
        return new ConversationSummary(row.getSessionId(), row.getTitle(), row.getUpdatedAt());
    }
}
