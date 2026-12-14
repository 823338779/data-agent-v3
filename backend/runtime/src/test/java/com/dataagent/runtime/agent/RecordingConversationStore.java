package com.dataagent.runtime.agent;

import com.dataagent.model.plan.ExecutionPlan;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentState;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.runtime.helper.ConversationTranscript;
import com.dataagent.runtime.persistence.ConversationStore;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;

final class RecordingConversationStore implements ConversationStore {
    final List<String> writes = new ArrayList<>();
    AgentState checkpoint;
    ExecutionPlan progress;
    WorkflowSnapshot workflow;
    AssistantMessage answer;
    ConversationRunStatus status;
    boolean failOnReceipt;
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
    public void pauseWorkflow(AccountIdentity identity, String runId, WorkflowSnapshot current, WorkflowSnapshot next) {
        writes.add("wf-pause/" + next.instanceId());
        workflow = next.withNodeState(ConversationTranscript.copyState(next.nodeState()))
                .withVersion(current.instanceVersion() + 1);
        workflowStatus = "WAITING";
    }

    @Override
    public void completeWorkflow(AccountIdentity identity, String runId, WorkflowSnapshot current, WorkflowSnapshot next) {
        writes.add("wf-complete/" + next.instanceId());
        workflow = next.withNodeState(ConversationTranscript.copyState(next.nodeState()))
                .withVersion(current.instanceVersion() + 1);
        workflowStatus = "COMPLETED";
    }

    @Override
    public void rejectWorkflowResume(AccountIdentity identity, String runId, WorkflowSnapshot current, String note, ExecutionPlan progress) {
        this.progress = progress;
        workflow = current.withAnswer(null).withVersion(current.instanceVersion() + 1);
        workflowStatus = "WAITING";
        status = ConversationRunStatus.FAILED;
    }

    @Override
    public void appendAssistant(AccountIdentity identity, String runId, int messageSequence, int modelIteration, AssistantMessage message) {
        writes.add("assistant/" + messageSequence + "/" + modelIteration);
    }

    @Override
    public void appendToolResult(AccountIdentity identity, String runId, int messageSequence, int modelIteration,
            int assistantMessageSequence, ToolResultPart result, long durationMs, ExecutionPlan progress) {
        interruptedDuringReceipt = Thread.currentThread().isInterrupted();
        if (failOnReceipt) throw new IllegalStateException("storage unavailable");
        if (progress != null) this.progress = progress;
        String origin = result.attributes().getOrDefault("runtime.toolOriginRun", runId);
        writes.add(result.id() + "/" + messageSequence + "/" + modelIteration + "/" + origin + "/" + assistantMessageSequence);
    }

    @Override
    public void finishCompleted(AccountIdentity identity, String runId, int messageSequence, int modelIteration,
            AgentState state, AssistantMessage answer, ExecutionPlan progress) {
        writes.add("finish/" + messageSequence + "/" + modelIteration);
        this.progress = progress;
        this.checkpoint = ConversationTranscript.copyChatState(state);
        this.answer = answer;
        status = ConversationRunStatus.COMPLETED;
    }

    @Override
    public void finishIncomplete(AccountIdentity identity, String runId, ConversationRunStatus status, String note,
            int messageSequence, int modelIteration, AssistantMessage partialMessage, ExecutionPlan progress) {
        this.progress = progress;
        this.status = status;
        if ("RUNNING".equals(workflowStatus)) {
            workflowStatus = status == ConversationRunStatus.ITERATION_LIMIT ? status.name() : "FAILED";
        }
        interruptedDuringIncomplete = Thread.currentThread().isInterrupted();
        answer = partialMessage;
    }
}
