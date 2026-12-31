package com.dataagent.app.conversation;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.agent.ContextCompression;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.persistence.RunMessageCursor;
import com.dataagent.model.workflow.WorkflowNodeProgress;
import com.dataagent.model.workflow.WorkflowNodeStatus;
import com.dataagent.model.workflow.WorkflowPauseCommit;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.persistence.service.ChatCheckpointPersistenceService;
import com.dataagent.persistence.service.ChatRunPersistenceService;
import com.dataagent.persistence.service.ChatSessionPersistenceService;
import com.dataagent.persistence.service.HistoryMessagePersistenceService;
import com.dataagent.persistence.service.HistoryMessages;
import com.dataagent.persistence.service.WorkflowInstancePersistenceService;
import com.dataagent.runtime.persistence.RunExecutionStore;
import com.dataagent.runtime.workflow.WorkflowGraph;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.MessagePart;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

/** 已受理活跃 Run 的运行期事件、工作流节点推进与终态/断点跨表短事务实现；不在模型或工具执行期间持有数据库事务。 */
@Service
@RequiredArgsConstructor
public class PostgresRunExecutionStore implements RunExecutionStore {

    private final ChatRunPersistenceService chatRunPersistenceService;
    private final ChatSessionPersistenceService chatSessionPersistenceService;
    private final HistoryMessagePersistenceService historyMessagePersistenceService;
    private final ChatCheckpointPersistenceService chatCheckpointPersistenceService;
    private final WorkflowInstancePersistenceService workflowInstancePersistenceService;

    @Override
    @Transactional
    public void startWorkflowAndRecordRunningNode(AccountIdentity identity, String sessionId, String runId,
            WorkflowSnapshot snapshot) {
        if (!sessionId.equals(lockActiveRunAndGetSessionId(identity.userId(), runId))) {
            throw new IllegalStateException("运行与工作流的会话不一致");
        }
        workflowInstancePersistenceService.start(identity, sessionId, runId, snapshot);
        historyMessagePersistenceService.appendNode(identity.userId(), sessionId, runId,
                snapshot.progress(WorkflowNodeStatus.RUNNING, null));
    }

    @Override
    @Transactional
    public WorkflowSnapshot advanceWorkflowAndRecordNodeEvents(AccountIdentity identity, String runId,
            WorkflowSnapshot current, WorkflowSnapshot next, WorkflowNodeProgress completedNode) {
        String sessionId = lockActiveRunAndGetSessionId(identity.userId(), runId);
        WorkflowSnapshot saved = workflowInstancePersistenceService.advance(identity, runId, current, next);
        historyMessagePersistenceService.appendNode(identity.userId(), sessionId, runId, completedNode);
        historyMessagePersistenceService.appendNode(identity.userId(), sessionId, runId,
                saved.progress(WorkflowNodeStatus.RUNNING, null));
        return saved;
    }

    @Override
    @Transactional
    public void completeWorkflowAndRecordNodeEvent(AccountIdentity identity, String runId,
            WorkflowSnapshot current, WorkflowSnapshot next, WorkflowNodeProgress completedNode) {
        if (next.pendingQuestion() != null || !WorkflowGraph.END.equals(next.nodeId())) {
            throw new IllegalArgumentException("工作流尚未到达结束节点");
        }
        String sessionId = lockActiveRunAndGetSessionId(identity.userId(), runId);
        workflowInstancePersistenceService.finish(identity, runId, current, next);
        historyMessagePersistenceService.appendNode(identity.userId(), sessionId, runId, completedNode);
    }

    @Override
    @Transactional
    public void recordCompressionEvent(AccountIdentity identity, String runId, int modelIteration,
            ContextCompression compression) {
        UUID userId = identity.userId();
        String sessionId = lockActiveRunAndGetSessionId(userId, runId);
        historyMessagePersistenceService.appendCompression(userId, sessionId, runId, modelIteration, compression);
    }

    @Override
    @Transactional
    public void recordAssistantToolRequest(RunMessageCursor cursor, AssistantMessage message) {
        UUID userId = cursor.identity().userId();
        String sessionId = lockActiveRunAndGetSessionId(userId, cursor.runId());
        appendAssistantHistoryMessage(userId, sessionId, cursor.runId(),
                cursor.messageSequence(), cursor.modelIteration(), message, false);
    }

    @Override
    @Transactional
    public void recordToolResultReceipt(RunMessageCursor cursor, int originAssistantSequence,
            ToolResultPart receipt, long durationMs) {
        UUID userId = cursor.identity().userId();
        String sessionId = lockActiveRunAndGetSessionId(userId, cursor.runId());
        historyMessagePersistenceService.append(userId, sessionId, cursor.runId(),
                HistoryMessages.restoreToolReceipt(cursor.messageSequence(), cursor.modelIteration(),
                        originAssistantSequence, receipt, durationMs));
    }

    @Override
    @Transactional
    public void completeRunWithCheckpoint(RunMessageCursor cursor, AgentLoopState checkpoint,
            AssistantMessage visibleReply) {
        UUID userId = cursor.identity().userId();
        String sessionId = lockActiveRunAndGetSessionId(userId, cursor.runId());
        appendVisibleReplySaveCheckpointAndFinishRun(userId, sessionId, cursor, checkpoint, visibleReply);
    }

    @Override
    @Transactional
    public void pauseWorkflowAndCompleteRunWithCheckpoint(RunMessageCursor cursor, AgentLoopState checkpoint,
            AssistantMessage visibleReply, WorkflowPauseCommit workflowPause) {
        if (workflowPause == null || workflowPause.next().pendingQuestion() == null) {
            throw new IllegalArgumentException("工作流尚未到达等待点");
        }
        UUID userId = cursor.identity().userId();
        String sessionId = lockActiveRunAndGetSessionId(userId, cursor.runId());
        // 工作流暂停态与主对话断点（含外键指针）、公开回复、Run COMPLETED 在同一事务内原子提交。
        WorkflowSnapshot saved = workflowInstancePersistenceService.finish(
                cursor.identity(), cursor.runId(), workflowPause.current(), workflowPause.next());
        checkpoint.setActiveWorkflow(saved);
        historyMessagePersistenceService.appendNode(userId, sessionId, cursor.runId(),
                saved.progress(WorkflowNodeStatus.WAITING, null));
        appendVisibleReplySaveCheckpointAndFinishRun(userId, sessionId, cursor, checkpoint, visibleReply);
    }

    @Override
    @Transactional
    public void abortRunWithoutCheckpoint(RunMessageCursor cursor, ConversationRunStatus terminalStatus,
            String statusNote, AssistantMessage partialReply) {
        if (terminalStatus == ConversationRunStatus.RUNNING || terminalStatus == ConversationRunStatus.COMPLETED) {
            throw new IllegalArgumentException("必须提交未完成运行的终态");
        }
        UUID userId = cursor.identity().userId();
        String sessionId = lockActiveRunAndGetSessionId(userId, cursor.runId());
        if (partialReply != null) {
            appendAssistantHistoryMessage(userId, sessionId, cursor.runId(),
                    cursor.messageSequence(), cursor.modelIteration(), partialReply, true);
        }
        workflowInstancePersistenceService.finishIncomplete(userId, cursor.runId(), terminalStatus);
        markRunFinishedAndTouchSession(userId, sessionId, cursor.runId(), terminalStatus, statusNote);
    }

    private void appendVisibleReplySaveCheckpointAndFinishRun(UUID userId, String sessionId,
            RunMessageCursor cursor, AgentLoopState checkpoint, AssistantMessage visibleReply) {
        appendAssistantHistoryMessage(userId, sessionId, cursor.runId(),
                cursor.messageSequence(), cursor.modelIteration(), visibleReply, false);
        chatCheckpointPersistenceService.put(userId, sessionId, cursor.runId(), checkpoint);
        markRunFinishedAndTouchSession(userId, sessionId, cursor.runId(), ConversationRunStatus.COMPLETED, null);
    }

    private void appendAssistantHistoryMessage(UUID userId, String sessionId, String runId,
            int messageSequence, int modelIteration, AssistantMessage message, boolean partial) {
        List<String> reasoningTexts = new ArrayList<>();
        for (MessagePart part : message.getParts()) {
            if (part instanceof ReasoningPart reasoning) {
                String visible = StringUtils.hasLength(reasoning.text()) ? reasoning.text() : reasoning.summary();
                if (StringUtils.hasLength(visible)) {
                    reasoningTexts.add(visible);
                }
            }
        }
        historyMessagePersistenceService.append(userId, sessionId, runId,
                HistoryMessages.restoreAssistant(messageSequence, modelIteration,
                        reasoningTexts, message.getText(), message.getToolCalls(), partial));
    }

    private void markRunFinishedAndTouchSession(UUID userId, String sessionId, String runId,
            ConversationRunStatus status, String note) {
        if (!chatRunPersistenceService.finish(userId, runId, status, note)) {
            throw new IllegalStateException("运行已结束");
        }
        chatSessionPersistenceService.touch(userId, sessionId);
    }

    private String lockActiveRunAndGetSessionId(UUID userId, String runId) {
        String sessionId = chatRunPersistenceService.lockActive(userId, runId);
        if (sessionId == null) {
            throw new IllegalStateException("运行不存在或已结束");
        }
        return sessionId;
    }
}
