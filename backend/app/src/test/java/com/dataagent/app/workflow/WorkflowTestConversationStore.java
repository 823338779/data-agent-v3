package com.dataagent.app.workflow;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentState;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.workflow.WorkflowPauseCommit;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.runtime.helper.ConversationTranscript;
import com.dataagent.runtime.persistence.ConversationStore;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;

final class WorkflowTestConversationStore implements ConversationStore {
    AgentState checkpoint;
    WorkflowSnapshot workflow;
    String workflowStatus;
    AssistantMessage answer;
    ConversationRunStatus status;

    AgentState restoreChat() {
        return checkpoint == null ? null : ConversationTranscript.copyChatState(checkpoint);
    }

    @Override
    public WorkflowSnapshot startWorkflow(AccountIdentity identity, String sessionId, String runId, WorkflowSnapshot initial) {
        workflow = initial;
        workflowStatus = "RUNNING";
        return initial;
    }

    @Override
    public WorkflowSnapshot advanceWorkflow(AccountIdentity identity, String runId, WorkflowSnapshot current, WorkflowSnapshot next) {
        workflow = next.withVersion(current.instanceVersion() + 1);
        return workflow;
    }

    @Override
    public void completeWorkflow(AccountIdentity identity, String runId, WorkflowSnapshot current, WorkflowSnapshot next) {
        workflow = next.withNodeState(ConversationTranscript.copyState(next.nodeState()))
                .withVersion(current.instanceVersion() + 1);
        workflowStatus = "COMPLETED";
    }

    @Override
    public void rejectWorkflowResume(AccountIdentity identity, String runId, WorkflowSnapshot current, String note) {
        workflow = current.withAnswer(null).withVersion(current.instanceVersion() + 1);
        workflowStatus = "WAITING";
        status = ConversationRunStatus.FAILED;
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
            AgentState state, AssistantMessage answer, WorkflowPauseCommit workflowPause) {
        if (workflowPause != null) {
            workflow = workflowPause.next().withNodeState(ConversationTranscript.copyState(workflowPause.next().nodeState()))
                    .withVersion(workflowPause.current().instanceVersion() + 1);
            workflowStatus = "WAITING";
        }
        this.checkpoint = ConversationTranscript.copyChatState(state);
        this.answer = answer;
        status = ConversationRunStatus.COMPLETED;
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
