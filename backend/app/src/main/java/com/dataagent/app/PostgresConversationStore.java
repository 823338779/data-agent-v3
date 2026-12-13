package com.dataagent.app;

import com.dataagent.model.persistence.AgentExecutionState;
import com.dataagent.model.agent.AgentState;
import com.dataagent.model.chat.UserAnswer;
import com.dataagent.model.memory.MemoryChange;
import com.dataagent.model.memory.MemoryWriteResponse;
import com.dataagent.persistence.service.UserMemoryService;
import com.dataagent.model.workflow.WorkflowReactState;
import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.workflow.WorkflowBinding;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.persistence.service.WorkflowInstanceStore;
import com.dataagent.runtime.workflow.WorkflowGraph;
import com.dataagent.model.persistence.Checkpoint;
import com.dataagent.model.persistence.CheckpointState;
import com.dataagent.model.persistence.ConversationRun;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.persistence.ConversationSnapshot;
import com.dataagent.model.persistence.ConversationSummary;
import com.dataagent.model.persistence.RunStartContext;
import com.dataagent.model.exception.ActiveConversationRunException;
import com.dataagent.persistence.service.ChatCheckpointPersistenceService;
import com.dataagent.runtime.persistence.ConversationStore;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.time.Instant;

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
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import tools.jackson.databind.json.JsonMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 跨表事务的入口；不在模型或工具调用期间持有数据库事务。 */
@Service
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
public class PostgresConversationStore implements ConversationStore {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** 维护会话标题、活动时间和接入同一会话的写锁。 */
    private final ChatSessionPersistenceService chatSessionPersistenceService;
    /** 登记每次提问，锁定活动运行并提交终态。 */
    private final ChatRunPersistenceService chatRunPersistenceService;
    private final HistoryMessagePersistenceService historyMessagePersistenceService;
    private final ChatCheckpointPersistenceService checkpoints;
    private final WorkflowInstanceStore workflowStore;
    private final UserAccountPersistenceService userAccountPersistenceService;
    private final GitChangeSetPersistenceService gitChangeSetPersistenceService;
    private final UserMemoryService userMemoryService;

    @Transactional
    public RunStartContext begin(AccountIdentity identity, String sessionId, UserMessage question,
            QuestionReply questionReply) {
        UUID userId = identity.userId();
        lockAccount(userId);
        // 标题只在会话创建时用作初值；恢复用账号和会话 ID，不用标题。
        chatSessionPersistenceService.createIfAbsent(userId, sessionId, ConversationSummary.titleFrom(question.getText()));
        if (!chatSessionPersistenceService.lock(userId, sessionId)) throw new AccountException(404, "NOT_FOUND", "会话不存在");
        if (chatRunPersistenceService.hasActive(userId, sessionId)) throw new ActiveConversationRunException();
        // 同一会话的活动 Run 已在前面拒绝；恢复从最近已提交的对话快照开始。
        Optional<Checkpoint> checkpoint = checkpoints.getLatestCompleted(userId, sessionId);
        CheckpointState state = checkpoint.map(Checkpoint::state).orElseGet(CheckpointState::empty);
        // 工作流待答从实例快照读取；没有等待实例才检查普通聊天的待答问题。
        WorkflowBinding waiting = workflowStore.waiting(userId, sessionId).orElse(null);
        if (waiting == null) {
            PendingQuestion pending = state.executionState().pendingQuestion();
            if (pending == null ? questionReply != null : !pending.accepts(questionReply, question.getText())) {
                throw new StaleQuestionReplyException();
            }
            if (pending != null) {
                // 领取后的失败不能让旧问题重新可用；完整回复成功时新 checkpoint 覆盖这份收尾状态。
                checkpoints.put(userId, sessionId, checkpoint.orElseThrow().runId(), closeClaimedQuestion(state, question.getText()));
            }
        } else {
            WorkflowSnapshot target = waiting.snapshot();
            PendingQuestion pending = target.pendingQuestion();
            if (!pending.accepts(questionReply, question.getText())) throw new StaleQuestionReplyException();
            // 节点内工具提问要校验原批次；节点自己发起的审阅不要求模型工具消息。
            if (target.activeReactState() != null) {
                // 升级前的节点调用没有公开历史；领取时补齐原批次并校正公开消息序号。
                List<Message> messages = target.activeReactState().messages();
                AssistantMessage batch = new AgentState(messages).lastAssistant();
                PendingToolBatch pendingToolBatch = target.activeReactState().pendingToolBatch();
                pendingToolBatch.verifyAgainst(batch);
                AssistantMessage stored = historyMessagePersistenceService.workflowQuestion(userId, sessionId, pendingToolBatch.originRunId(), pending, batch,
                        pendingToolBatch.completedReceipts());
                int originAssistantMessageSequence = ((Number) stored.getMetadata().get(HistoryMessages.MESSAGE_SEQUENCE)).intValue();
                WorkflowReactState frame = new WorkflowReactState(target.activeReactState().nodeVisitId(),
                        target.activeReactState().agentName(), messages, target.activeReactState().modelIterationCount(),
                        pendingToolBatch.withOriginSequence(originAssistantMessageSequence));
                target = new WorkflowSnapshot(target.workflowName(), target.definitionVersion(), target.nodeId(), target.nodeVisitId(),
                        target.businessData(), frame, target.pendingQuestion(), target.answer());
                waiting = new WorkflowBinding(waiting.workflowInstanceId(), waiting.instanceVersion(), target);
            }
        }
        String runId = UUID.randomUUID().toString();
        chatRunPersistenceService.create(userId, runId, sessionId);
        // 新 Run、工作流答复领取和用户消息处于同一个受理事务。
        WorkflowBinding claimed = waiting == null ? null : workflowStore.claim(userId, sessionId, runId, waiting,
                new UserAnswer(questionReply, question.getText(), Instant.now().toString()));
        historyMessagePersistenceService.append(userId, sessionId, runId, new UserMessage(question.getText()));
        chatSessionPersistenceService.touch(userId, sessionId);
        // 内存保留领取前的原始断点供本次执行；落库的旧待答已被消费。
        return new RunStartContext(runId, state, checkpoint.isPresent(), claimed);
    }

    private static CheckpointState closeClaimedQuestion(CheckpointState state, String answer) {
        AgentState claimed = new AgentState(state.executionState().messages());
        AssistantMessage batch = claimed.lastAssistant();
        PendingToolBatch pending = state.executionState().pendingToolBatch();
        pending.verifyAgainst(batch);
        List<ToolResultPart> receipts = new ArrayList<>(pending.completedReceipts());
        List<AssistantMessage.ToolCall> calls = batch.getToolCalls();
        // 备用快照补齐模型协议：未确认的工具结果明确标未知，不能把它解释为回执成功。
        for (AssistantMessage.ToolCall call : calls.subList(receipts.size(), calls.size())) {
            boolean answered = pending.memoryChange() == null && call.id().equals(pending.pendingQuestion().toolCallId());
            receipts.add(ConversationTranscript.toolResult(call, answered
                    ? answer : "执行结果未确认，不自动重试"));
        }
        claimed.insertToolResponse(ToolResponseMessage.builder().results(receipts).build());
        return new CheckpointState(new AgentExecutionState(claimed.messages(), null), state.businessData());
    }

    @Override
    @Transactional
    public WorkflowBinding startWorkflow(AccountIdentity identity, String sessionId, String runId, WorkflowSnapshot initial,
            int messageSequence, int modelIteration, int assistantMessageSequence, List<ToolResultPart> receipts) {
        // 启动回执和尾部未执行状态只有在同一事务成功绑定工作流时才可见。
        if (!sessionId.equals(lockActiveRunAndGetSessionId(identity.userId(), runId))) {
            throw new IllegalStateException("运行与工作流的会话不一致");
        }
        WorkflowBinding binding = workflowStore.start(identity, sessionId, runId, initial);
        for (ToolResultPart receipt : receipts) {
            appendToolResult(identity, runId, messageSequence++, modelIteration, assistantMessageSequence, receipt, 0);
        }
        return binding;
    }

    @Override
    @Transactional
    public WorkflowBinding advanceWorkflow(AccountIdentity identity, String runId, WorkflowBinding current, WorkflowSnapshot next) {
        lockActiveRunAndGetSessionId(identity.userId(), runId);
        appendWorkflowAnswer(identity, runId, current);
        return workflowStore.advance(identity, runId, current, next);
    }

    @Override
    @Transactional
    public void finishWorkflow(AccountIdentity identity, String runId, WorkflowBinding current, WorkflowSnapshot next,
            CheckpointState publicState, int messageSequence, int modelIteration, AssistantMessage publicAnswer) {
        if (next.pendingQuestion() == null && !WorkflowGraph.END.equals(next.nodeId())) {
            throw new IllegalArgumentException("工作流尚未到达等待点或结束节点");
        }
        UUID userId = identity.userId();
        String sessionId = lockActiveRunAndGetSessionId(userId, runId);
        appendWorkflowAnswer(identity, runId, current);
        // 问题调用、回答回执与工作流状态在同一事务提交。
        workflowStore.finish(identity, runId, current, next);
        if (publicAnswer.hasToolCalls() || !publicAnswer.getText().isEmpty()) {
            appendAssistantMessage(userId, sessionId, runId, messageSequence, modelIteration, publicAnswer, false);
        }
        // 活动问题只由工作流持有，领取后刷新会话即可看到它已消费。
        CheckpointState transcript = new CheckpointState(new AgentExecutionState(publicState.executionState().messages(), null),
                publicState.businessData());
        checkpoints.put(userId, sessionId, runId, transcript);
        finishRun(userId, sessionId, runId, ConversationRunStatus.COMPLETED, null);
    }

    private void appendWorkflowAnswer(AccountIdentity identity, String runId, WorkflowBinding current) {
        WorkflowSnapshot snapshot = current.snapshot();
        if (snapshot.answer() == null || snapshot.activeReactState() != null) return;
        UUID userId = identity.userId();
        String sessionId = lockActiveRunAndGetSessionId(userId, runId);
        Checkpoint origin = checkpoints.getLatestCompleted(userId, sessionId).orElseThrow();
        PendingQuestion pending = snapshot.pendingQuestion();
        AssistantMessage question = historyMessagePersistenceService.workflowQuestion(userId, sessionId, origin.runId(),
                pending, ConversationTranscript.workflowQuestion(pending), List.of());
        int assistantMessageSequence = ((Number) question.getMetadata().get(HistoryMessages.MESSAGE_SEQUENCE)).intValue();
        ToolResultPart receipt = ConversationTranscript.toolResult(question.getToolCalls().get(0), snapshot.answer().answerText())
                .withAttributes(Map.of(ConversationTranscript.TOOL_ORIGIN_RUN, origin.runId()));
        appendToolResult(identity, runId, 1, 1, assistantMessageSequence, receipt, 0);
    }

    /** 节点已接受回答后执行失败，用户回答仍作为原提问的回执保存。 */
    @Transactional
    public void finishWorkflowIncomplete(AccountIdentity identity, String runId, WorkflowBinding current,
            ConversationRunStatus status, String note, int messageSequence, int modelIteration) {
        appendWorkflowAnswer(identity, runId, current);
        finishIncomplete(identity, runId, status, note, messageSequence, modelIteration, null);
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
    public ToolResultPart resolveMemory(AccountIdentity identity, String runId, int messageSequence, int modelIteration,
            PendingToolBatch pending, UserAnswer answer) {
        UUID userId = identity.userId();
        lockActiveRunAndGetSessionId(userId, runId);
        PendingQuestion question = pending.pendingQuestion();
        if (!question.accepts(answer.questionReply(), answer.answerText())) throw new StaleQuestionReplyException();

        MemoryChange change = pending.memoryChange();
        UUID id = change.after() == null ? change.before().item().id() : change.after().id();
        String status = "cancelMemory".equals(answer.questionReply().selectedAction())
                ? "cancelled" : applyMemoryChange(userId, change);
        boolean conflict = "conflict".equals(status);
        Map<String, String> attributes = new LinkedHashMap<>();
        if (conflict) attributes.put("memory.conflictId", id.toString());
        if ("cancelled".equals(status)) attributes.put(ConversationTranscript.TOOL_SKIPPED, "true");
        String text = JSON.writeValueAsString(new MemoryWriteResponse(status, id));
        ToolResultPart result = new ToolResultPart(question.toolCallId(), pending.questionToolName(), List.of(TextPart.of(text)),
                conflict, null, Map.copyOf(attributes));
        attributes.put(ConversationTranscript.TOOL_ORIGIN_RUN, pending.originRunId());
        appendToolResult(identity, runId, messageSequence, modelIteration, pending.originAssistantMessageSequence(),
                result.withAttributes(attributes), 0);
        return result;
    }

    private String applyMemoryChange(UUID userId, MemoryChange change) {
        return switch (change.operation()) {
            case "create" -> {
                userMemoryService.insert(userId, change.after());
                yield "created";
            }
            case "update" -> userMemoryService.replace(userId, change.after(), change.before().version())
                    ? "updated" : "conflict";
            case "delete" -> userMemoryService.softDelete(userId, change.before().item().id(), change.before().version())
                    ? "deleted" : "conflict";
            default -> throw new IllegalArgumentException("不支持的记忆变更");
        };
    }

    @Override
    @Transactional
    public void appendToolResult(AccountIdentity identity, String runId, int messageSequence, int modelIteration, int assistantMessageSequence,
            ToolResultPart result, long durationMs) {
        UUID userId = identity.userId();
        String sessionId = lockActiveRunAndGetSessionId(userId, runId);
        // 回执写在当前执行 Run 下，关联字段可以指回之前 Run 的调用消息。
        historyMessagePersistenceService.append(userId, sessionId, runId, HistoryMessages.restoreToolReceipt(
                messageSequence, modelIteration, assistantMessageSequence, result, durationMs));
    }

    @Override
    @Transactional
    public void finishCompleted(AccountIdentity identity, String runId, int messageSequence, int modelIteration,
            CheckpointState state, AssistantMessage answer) {
        UUID userId = identity.userId();
        String sessionId = lockActiveRunAndGetSessionId(userId, runId);
        appendAssistantMessage(userId, sessionId, runId, messageSequence, modelIteration, answer, false);
        // 普通聊天最后的回复、快照和成功终态需要同时提交。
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
        // 失败只记录状态和可见正文，不把未完成的消息覆盖为新的可恢复快照。
        workflowStore.finishIncomplete(userId, runId, status);
        finishRun(userId, sessionId, runId, status, note);
    }

    private void finishRun(UUID userId, String sessionId, String runId, ConversationRunStatus status, String note) {
        if (!chatRunPersistenceService.finish(userId, runId, status, note)) throw new IllegalStateException("运行已结束");
        chatSessionPersistenceService.touch(userId, sessionId);
    }

    /** 工具范围校验发生在恢复副作用前：归还原待答现场，只将本次 Run 标记失败。 */
    @Transactional
    public void rejectWorkflowResume(AccountIdentity identity, String runId, WorkflowBinding current, String note) {
        String sessionId = lockActiveRunAndGetSessionId(identity.userId(), runId);
        // 归还的是原节点的等待快照，清掉这次领取的答复后可重新回答。
        WorkflowSnapshot waiting = current.snapshot().withAnswer(null);
        if (waiting.pendingQuestion() == null) throw new IllegalStateException("待归还的工作流没有待答问题");
        workflowStore.finish(identity, runId, current, waiting);
        finishRun(identity.userId(), sessionId, runId, ConversationRunStatus.FAILED, note);
    }

    public List<ConversationSummary> recent(AccountIdentity identity) {
        UUID userId = identity.userId();
        return chatSessionPersistenceService.recent(userId).stream().map(PostgresConversationStore::summary).toList();
    }

    @Transactional(readOnly = true, isolation = Isolation.SERIALIZABLE)
    public Optional<ConversationSnapshot> snapshot(AccountIdentity identity, String sessionId) {
        UUID userId = identity.userId();
        return Optional.ofNullable(chatSessionPersistenceService.find(userId, sessionId))
                .map(session -> new ConversationSnapshot(summary(session), readRuns(userId, sessionId),
                        workflowStore.publicQuestion(userId, sessionId).or(() -> checkpoints.getLatestCompleted(userId, sessionId)
                                .map(saved -> saved.state().executionState().pendingQuestion())).orElse(null)));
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
        workflowStore.interruptActive();
        chatRunPersistenceService.interruptActive(ConversationRun.RESTART_NOTE);
    }

    private void appendAssistantMessage(UUID userId, String sessionId, String runId, int messageSequence, int modelIteration,
            AssistantMessage message, boolean partial) {
        // 历史只保存公开正文与工具请求，模型的隐藏推理和供应商元数据不落库。
        historyMessagePersistenceService.append(userId, sessionId, runId, HistoryMessages.restoreAssistant(
                messageSequence, modelIteration, message.getText(), message.getToolCalls(), partial));
    }

    private List<ConversationRun> readRuns(UUID userId, String sessionId) {
        // 聊天历史从公开消息表组装，不序列化或返回内部恢复快照。
        Map<String, List<Message>> messagesByRunId = historyMessagePersistenceService.messagesByRun(userId, sessionId);
        return chatRunPersistenceService.forSession(userId, sessionId).stream().map(row -> new ConversationRun(row.getRunId(), ConversationRunStatus.valueOf(row.getRunStatus()),
                row.getStatusNote(), List.copyOf(messagesByRunId.getOrDefault(row.getRunId(), List.of())))).toList();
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
