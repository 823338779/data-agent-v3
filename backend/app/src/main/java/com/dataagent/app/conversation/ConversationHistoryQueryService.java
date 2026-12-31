package com.dataagent.app.conversation;

import com.dataagent.app.ods.OdsBindingService;
import com.dataagent.app.workflow.DbtModelingWorkflow;
import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.ods.OdsBinding;
import com.dataagent.model.persistence.ConversationHistoryEvent;
import com.dataagent.model.persistence.ConversationHistoryView;
import com.dataagent.model.persistence.ConversationRun;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.persistence.entity.ChatCheckpointEntity;
import com.dataagent.persistence.entity.ChatRunEntity;
import com.dataagent.persistence.entity.ChatSessionEntity;
import com.dataagent.persistence.service.ChatCheckpointPersistenceService;
import com.dataagent.persistence.service.ChatRunPersistenceService;
import com.dataagent.persistence.service.ChatSessionPersistenceService;
import com.dataagent.persistence.service.HistoryMessagePersistenceService;
import com.dataagent.persistence.service.WorkflowInstancePersistenceService;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 只读拼装会话完整历史视图（含当前有效待答问题定位、旧版 dbt 工作流结果补齐与 ODS 绑定视图）。 */
@Service
@RequiredArgsConstructor
public class ConversationHistoryQueryService {

    private final ChatSessionPersistenceService chatSessionPersistenceService;
    private final ChatCheckpointPersistenceService chatCheckpointPersistenceService;
    private final WorkflowInstancePersistenceService workflowInstancePersistenceService;
    private final ChatRunPersistenceService chatRunPersistenceService;
    private final HistoryMessagePersistenceService historyMessagePersistenceService;
    private final OdsBindingService odsBindings;

    // PostgreSQL 只读 REPEATABLE_READ 以单次 MVCC 快照保证多表读取一致，同时避免 SERIALIZABLE 谓词锁与 40001 冲突。
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Optional<ConversationHistoryView> findConversationHistoryView(AccountIdentity identity, String sessionId) {
        UUID userId = identity.userId();
        ChatSessionEntity session = chatSessionPersistenceService.find(userId, sessionId);
        if (session == null) {
            return Optional.empty();
        }
        Optional<ChatCheckpointEntity> checkpoint = chatCheckpointPersistenceService.getLatestCompleted(userId, sessionId);
        AgentLoopState latestCheckpoint = checkpoint.map(chatCheckpointPersistenceService::decode).orElse(null);
        String linkedWorkflowId = checkpoint.map(ChatCheckpointEntity::getWorkflowInstanceId).orElse(null);
        WorkflowSnapshot waitingWorkflow = latestCheckpoint != null && linkedWorkflowId != null
                ? workflowInstancePersistenceService.findWaiting(userId, sessionId).orElse(null)
                : null;
        List<ConversationRun> runs = loadRunsWithEvents(userId, sessionId);
        return Optional.of(buildHistoryView(
                session, runs, latestCheckpoint, linkedWorkflowId, waitingWorkflow, odsBindings.view(session)));
    }

    static ConversationHistoryView buildHistoryView(
            ChatSessionEntity session,
            List<ConversationRun> runs,
            AgentLoopState latestCheckpoint,
            String linkedWorkflowId,
            WorkflowSnapshot waitingWorkflow,
            OdsBinding odsBinding) {
        if (latestCheckpoint != null
                && linkedWorkflowId != null
                && WorkflowPauseSupport.matchesWaitingWorkflow(linkedWorkflowId, waitingWorkflow)) {
            latestCheckpoint.setActiveWorkflow(waitingWorkflow);
        }
        PendingQuestion pendingQuestion = latestCheckpoint == null ? null : latestCheckpoint.pendingQuestion();
        PendingToolBatch pendingBatch = latestCheckpoint == null ? null : latestCheckpoint.getPendingToolBatch();
        String pendingToolCallId = pendingQuestion == null ? null
                : pendingBatch.pausedToolCall(latestCheckpoint.lastAssistant()).id();
        String pendingToolOriginRunId = pendingQuestion == null ? null : pendingBatch.origin().runId();
        return new ConversationHistoryView(
                session.toSummary(), runs, pendingQuestion, pendingToolCallId, pendingToolOriginRunId, odsBinding);
    }

    private List<ConversationRun> loadRunsWithEvents(UUID userId, String sessionId) {
        Map<String, List<ConversationHistoryEvent>> eventsByRun = historyMessagePersistenceService.eventsByRun(userId, sessionId);
        List<ChatRunEntity> runs = chatRunPersistenceService.forSession(userId, sessionId);
        backfillLegacyDbtWorkflowOutputs(userId, sessionId, runs, eventsByRun);
        return runs.stream()
                .map(row -> new ConversationRun(
                        row.getRunId(),
                        ConversationRunStatus.valueOf(row.getRunStatus()),
                        row.getStatusNote(),
                        List.copyOf(eventsByRun.getOrDefault(row.getRunId(), List.of()))))
                .toList();
    }

    /** 只有完全没有节点事件的旧实例，才在最后一轮补充它仍然保存的结果。 */
    private void backfillLegacyDbtWorkflowOutputs(UUID userId, String sessionId, List<ChatRunEntity> runs,
            Map<String, List<ConversationHistoryEvent>> eventsByRun) {
        Map<String, String> lastRunByInstance = new LinkedHashMap<>();
        for (ChatRunEntity row : runs) {
            if (row.getWorkflowInstanceId() != null) {
                lastRunByInstance.put(row.getWorkflowInstanceId(), row.getRunId());
            }
        }
        for (List<ConversationHistoryEvent> runEvents : eventsByRun.values()) {
            for (ConversationHistoryEvent event : runEvents) {
                if (event.node() != null) {
                    lastRunByInstance.remove(event.node().instanceId());
                }
            }
        }
        if (lastRunByInstance.isEmpty()) {
            return;
        }
        workflowInstancePersistenceService.completedSnapshots(userId, sessionId, lastRunByInstance.keySet())
                .forEach((instanceId, snapshot) -> {
                    if (DbtModelingWorkflow.NAME.equals(snapshot.workflowName())) {
                        List<ConversationHistoryEvent> targetRunEvents = eventsByRun.get(lastRunByInstance.get(instanceId));
                        DbtModelingWorkflow.savedOutputs(snapshot)
                                .forEach(node -> targetRunEvents.add(new ConversationHistoryEvent(null, node)));
                    }
                });
    }
}
