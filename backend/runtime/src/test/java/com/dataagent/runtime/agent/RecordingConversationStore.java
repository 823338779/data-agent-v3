package com.dataagent.runtime.agent;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.agent.ContextCompression;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.workflow.PausedAgentNode;
import com.dataagent.model.workflow.WorkflowNodeProgress;
import com.dataagent.model.workflow.WorkflowPauseCommit;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.runtime.helper.ConversationTranscript;
import com.dataagent.runtime.persistence.ConversationStore;
import java.util.ArrayList;
import java.util.List;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;

public final class RecordingConversationStore implements ConversationStore {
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
    public void startWorkflow(AccountIdentity identity, String sessionId, String runId, WorkflowSnapshot snapshot) {
        workflow = snapshot;
        workflowStatus = "RUNNING";
    }

    @Override
    public WorkflowSnapshot advanceWorkflow(AccountIdentity identity, String runId, WorkflowSnapshot current, WorkflowSnapshot next,
            WorkflowNodeProgress completed) {
        workflow = next.withVersion(current.instanceVersion() + 1);
        return workflow;
    }

    @Override
    public void completeWorkflow(AccountIdentity identity, String runId, WorkflowSnapshot current, WorkflowSnapshot next,
            WorkflowNodeProgress completed) {
        writes.add("wf-complete/" + next.instanceId());
        workflow = copySnapshot(next).withVersion(current.instanceVersion() + 1);
        workflowStatus = "COMPLETED";
    }

    @Override
    public void appendCompression(AccountIdentity identity, String runId, int iteration, ContextCompression compression) {
        writes.add("compression/" + iteration + "/" + compression.status());
    }

    @Override
    public void appendAssistant(AccountIdentity identity, String runId, int messageSequence, int modelIteration, AssistantMessage message) {
        writes.add("assistant/" + messageSequence + "/" + modelIteration);
        persistedAssistants.add(message);
    }

    @Override
    public void appendToolResult(AccountIdentity identity, String runId, int messageSequence, int modelIteration,
            int assistantMessageSequence, ToolResultPart result, long durationMs) {
        interruptedDuringReceipt = Thread.currentThread().isInterrupted();
        if (failOnReceipt) throw new IllegalStateException("storage unavailable");
        String origin = result.attributes().getOrDefault("runtime.toolOriginRun", runId);
        writes.add(result.id() + "/" + messageSequence + "/" + modelIteration + "/" + origin + "/" + assistantMessageSequence);
    }

    @Override
    public void finishCompleted(AccountIdentity identity, String runId, int messageSequence, int modelIteration,
            AgentLoopState state, AssistantMessage answer, WorkflowPauseCommit workflowPause) {
        if (failOnFinish) throw new IllegalStateException("finish storage unavailable");
        if (workflowPause != null) {
            writes.add("wf-pause/" + workflowPause.next().instanceId());
            workflow = copySnapshot(workflowPause.next()).withVersion(workflowPause.current().instanceVersion() + 1);
            state.setActiveWorkflow(workflow);
            workflowStatus = "WAITING";
        }
        writes.add("finish/" + messageSequence + "/" + modelIteration);
        this.checkpoint = ConversationTranscript.copyState(state);
        this.answer = answer;
        status = ConversationRunStatus.COMPLETED;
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
    public void finishIncomplete(AccountIdentity identity, String runId, ConversationRunStatus status, String note,
            int messageSequence, int modelIteration, AssistantMessage partialMessage) {
        this.status = status;
        if ("RUNNING".equals(workflowStatus)) {
            workflowStatus = status == ConversationRunStatus.ITERATION_LIMIT ? status.name() : "FAILED";
        }
        interruptedDuringIncomplete = Thread.currentThread().isInterrupted();
        answer = partialMessage;
    }
}
