package com.dataagent.app.workflow;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.agent.ContextCompression;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.workflow.PausedAgentNode;
import com.dataagent.model.workflow.WorkflowPauseCommit;
import com.dataagent.model.workflow.WorkflowNodeProgress;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.runtime.helper.ConversationTranscript;
import com.dataagent.runtime.persistence.ConversationStore;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;

final class WorkflowTestConversationStore implements ConversationStore {
    AgentLoopState checkpoint;
    WorkflowSnapshot workflow;
    String workflowStatus;
    AssistantMessage answer;
    ConversationRunStatus status;

    AgentLoopState restoreChat() {
        return checkpoint == null ? null : ConversationTranscript.copyState(checkpoint);
    }

    AgentLoopState claimWaitingChat() {
        if (checkpoint == null) {
            return null;
        }
        AgentLoopState copy = ConversationTranscript.copyState(checkpoint);
        if (copy.getActiveWorkflow() != null) {
            copy.setActiveWorkflow(workflow.withVersion(workflow.instanceVersion() + 1));
        }
        return copy;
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
        workflow = copySnapshot(next).withVersion(current.instanceVersion() + 1);
        workflowStatus = "COMPLETED";
    }

    @Override
    public void appendCompression(AccountIdentity identity, String runId, int iteration, ContextCompression compression) {
    }

    @Override
    public void appendAssistant(AccountIdentity identity, String runId, int messageSequence, int modelIteration, AssistantMessage message) {
    }

    @Override
    public void appendToolResult(AccountIdentity identity, String runId, int messageSequence, int modelIteration,
            int assistantMessageSequence, ToolResultPart result, long durationMs) {
    }

    @Override
    public void finishCompleted(AccountIdentity identity, String runId, int messageSequence, int modelIteration,
            AgentLoopState state, AssistantMessage answer, WorkflowPauseCommit workflowPause) {
        if (workflowPause != null) {
            workflow = copySnapshot(workflowPause.next()).withVersion(workflowPause.current().instanceVersion() + 1);
            workflowStatus = "WAITING";
            state.setActiveWorkflow(workflow);
        }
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
        answer = partialMessage;
    }
}
