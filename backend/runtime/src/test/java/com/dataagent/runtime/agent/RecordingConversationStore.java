package com.dataagent.runtime.agent;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentState;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.workflow.WorkflowPauseCommit;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.runtime.helper.ConversationTranscript;
import com.dataagent.runtime.persistence.ConversationStore;
import java.util.ArrayList;
import java.util.List;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;

final class RecordingConversationStore implements ConversationStore {
    final List<String> writes = new ArrayList<>();
    final List<AssistantMessage> persistedAssistants = new ArrayList<>();
    AgentState checkpoint;
    WorkflowSnapshot workflow;
    AssistantMessage answer;
    ConversationRunStatus status;
    boolean failOnReceipt;
    boolean failOnFinish;
    boolean interruptedDuringReceipt;
    boolean interruptedDuringIncomplete;

    String workflowStatus;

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
        writes.add("wf-complete/" + next.instanceId());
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
            AgentState state, AssistantMessage answer, WorkflowPauseCommit workflowPause) {
        if (failOnFinish) throw new IllegalStateException("finish storage unavailable");
        if (workflowPause != null) {
            writes.add("wf-pause/" + workflowPause.next().instanceId());
            workflow = workflowPause.next().withNodeState(ConversationTranscript.copyState(workflowPause.next().nodeState()))
                    .withVersion(workflowPause.current().instanceVersion() + 1);
            workflowStatus = "WAITING";
        }
        writes.add("finish/" + messageSequence + "/" + modelIteration);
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
        interruptedDuringIncomplete = Thread.currentThread().isInterrupted();
        answer = partialMessage;
    }
}
