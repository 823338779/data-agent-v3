package com.dataagent.runtime.agent;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.agent.ContextCompression;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.persistence.RunMessageCursor;
import com.dataagent.model.workflow.PausedAgentNode;
import com.dataagent.model.workflow.WorkflowNodeProgress;
import com.dataagent.model.workflow.WorkflowPauseCommit;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.runtime.helper.ConversationTranscript;
import com.dataagent.runtime.persistence.RunExecutionStore;
import java.util.ArrayList;
import java.util.List;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;

public final class RecordingRunExecutionStore implements RunExecutionStore {
    final List<String> writes = new ArrayList<>();
    final List<AssistantMessage> persistedAssistants = new ArrayList<>();
    AgentLoopState checkpoint;
    WorkflowSnapshot workflow;
    AssistantMessage answer;
    ConversationRunStatus status;
    boolean failOnReceipt;
    boolean failOnFinish;
    boolean interruptedDuringReceipt;
    boolean interruptedDuringIncomplete;

    String workflowStatus;

    AgentLoopState restoreChat() {
        return checkpoint == null ? null : ConversationTranscript.copyState(checkpoint);
    }

    AgentLoopState claimWaitingChat() {
        if (checkpoint == null) {
            return null;
        }
        AgentLoopState restored = ConversationTranscript.copyState(checkpoint);
        if (restored.getActiveWorkflow() != null && workflow != null) {
            workflow = workflow.withVersion(workflow.instanceVersion() + 1);
            restored.setActiveWorkflow(copySnapshot(workflow));
            workflowStatus = "RUNNING";
        }
        return restored;
    }

    @Override
    public void startWorkflowAndRecordRunningNode(AccountIdentity identity, String sessionId, String runId, WorkflowSnapshot snapshot) {
        workflow = snapshot;
        workflowStatus = "RUNNING";
    }

    @Override
    public WorkflowSnapshot advanceWorkflowAndRecordNodeEvents(AccountIdentity identity, String runId,
            WorkflowSnapshot current, WorkflowSnapshot next, WorkflowNodeProgress completedNode) {
        workflow = next.withVersion(current.instanceVersion() + 1);
        return workflow;
    }

    @Override
    public void completeWorkflowAndRecordNodeEvent(AccountIdentity identity, String runId,
            WorkflowSnapshot current, WorkflowSnapshot next, WorkflowNodeProgress completedNode) {
        writes.add("wf-complete/" + next.instanceId());
        workflow = copySnapshot(next).withVersion(current.instanceVersion() + 1);
        workflowStatus = "COMPLETED";
    }

    @Override
    public void recordCompressionEvent(AccountIdentity identity, String runId, int modelIteration, ContextCompression compression) {
        writes.add("compression/" + modelIteration + "/" + compression.status());
    }

    @Override
    public void recordAssistantToolRequest(RunMessageCursor cursor, AssistantMessage message) {
        writes.add("assistant/" + cursor.messageSequence() + "/" + cursor.modelIteration());
        persistedAssistants.add(message);
    }

    @Override
    public void recordToolResultReceipt(RunMessageCursor cursor, int originAssistantSequence, ToolResultPart receipt, long durationMs) {
        interruptedDuringReceipt = Thread.currentThread().isInterrupted();
        if (failOnReceipt) throw new IllegalStateException("storage unavailable");
        String origin = receipt.attributes().getOrDefault("runtime.toolOriginRun", cursor.runId());
        writes.add(receipt.id() + "/" + cursor.messageSequence() + "/" + cursor.modelIteration() + "/" + origin + "/" + originAssistantSequence);
    }

    @Override
    public void completeRunWithCheckpoint(RunMessageCursor cursor, AgentLoopState checkpoint, AssistantMessage visibleReply) {
        if (failOnFinish) throw new IllegalStateException("finish storage unavailable");
        writes.add("finish/" + cursor.messageSequence() + "/" + cursor.modelIteration());
        this.checkpoint = ConversationTranscript.copyState(checkpoint);
        this.answer = visibleReply;
        status = ConversationRunStatus.COMPLETED;
    }

    @Override
    public void pauseWorkflowAndCompleteRunWithCheckpoint(RunMessageCursor cursor, AgentLoopState checkpoint,
            AssistantMessage visibleReply, WorkflowPauseCommit workflowPause) {
        if (failOnFinish) throw new IllegalStateException("finish storage unavailable");
        writes.add("wf-pause/" + workflowPause.next().instanceId());
        workflow = copySnapshot(workflowPause.next()).withVersion(workflowPause.current().instanceVersion() + 1);
        checkpoint.setActiveWorkflow(workflow);
        workflowStatus = "WAITING";
        completeRunWithCheckpoint(cursor, checkpoint, visibleReply);
    }

    private static WorkflowSnapshot copySnapshot(WorkflowSnapshot source) {
        PausedAgentNode paused = source.pausedAgent() == null ? null
                : new PausedAgentNode(source.pausedAgent().agentName(),
                        ConversationTranscript.copyState(source.pausedAgent().agentState()));
        return new WorkflowSnapshot(source.instanceId(), source.instanceVersion(), source.workflowName(),
                source.definitionVersion(), source.nodeId(), source.nodeVisitId(),
                ConversationTranscript.copyValues(source.variables()), paused,
                source.humanQuestion());
    }

    @Override
    public void abortRunWithoutCheckpoint(RunMessageCursor cursor, ConversationRunStatus terminalStatus,
            String statusNote, AssistantMessage partialReply) {
        this.status = terminalStatus;
        if ("RUNNING".equals(workflowStatus)) {
            workflowStatus = terminalStatus == ConversationRunStatus.ITERATION_LIMIT ? terminalStatus.name() : "FAILED";
        }
        interruptedDuringIncomplete = Thread.currentThread().isInterrupted();
        answer = partialReply;
    }
}
