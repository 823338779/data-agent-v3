package com.dataagent.runtime.agent;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentState;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.chat.UserAnswer;
import com.dataagent.model.memory.MemoryChange;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.runtime.helper.ConversationTranscript;
import com.dataagent.runtime.persistence.ConversationStore;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;

final class RecordingConversationStore implements ConversationStore {
    final List<String> writes = new ArrayList<>();
    AgentState checkpoint;
    WorkflowSnapshot workflow;
    AssistantMessage answer;
    ConversationRunStatus status;
    boolean failOnReceipt;
    final List<MemoryChange> decisions = new ArrayList<>();
    final Queue<ToolResultPart> memoryReceipts = new ArrayDeque<>();

    AgentState restoreChat() {
        return checkpoint == null ? null : ConversationTranscript.copyChatState(checkpoint);
    }

    @Override
    public ToolResultPart resolveMemory(AccountIdentity identity, String runId, int messageSequence, int modelIteration,
            PendingToolBatch pending, UserAnswer answer) {
        ToolResultPart result = memoryReceipts.remove();
        appendToolResult(identity, runId, messageSequence, modelIteration, pending.originAssistantMessageSequence(),
                result.withAttributes(Map.of("runtime.toolOriginRun", pending.originRunId())), 0);
        decisions.add(pending.memoryChange());
        return result;
    }

    @Override
    public WorkflowSnapshot startWorkflow(AccountIdentity identity, String sessionId, String runId, WorkflowSnapshot initial,
            int messageSequence, int modelIteration, int assistantMessageSequence, List<ToolResultPart> receipts) {
        for (ToolResultPart receipt : receipts) {
            appendToolResult(identity, runId, messageSequence++, modelIteration, assistantMessageSequence, receipt, 0);
        }
        return initial;
    }

    @Override
    public WorkflowSnapshot advanceWorkflow(AccountIdentity identity, String runId, WorkflowSnapshot current, WorkflowSnapshot next) {
        return next.withVersion(current.instanceVersion() + 1);
    }

    @Override
    public void finishWorkflow(AccountIdentity identity, String runId, WorkflowSnapshot current, WorkflowSnapshot next,
            AgentState publicState, int messageSequence, int modelIteration, AssistantMessage publicAnswer) {
        workflow = next.withNodeState(ConversationTranscript.copyState(next.nodeState()))
                .withVersion(current.instanceVersion() + 1);
        finishCompleted(identity, runId, messageSequence, modelIteration, publicState, publicAnswer);
    }

    @Override
    public void finishWorkflowIncomplete(AccountIdentity identity, String runId, WorkflowSnapshot current,
            ConversationRunStatus status, String note, int messageSequence, int modelIteration) {
        this.status = status;
    }

    @Override
    public void rejectWorkflowResume(AccountIdentity identity, String runId, WorkflowSnapshot current, String note) {
        workflow = current.withAnswer(null).withVersion(current.instanceVersion() + 1);
        status = ConversationRunStatus.FAILED;
    }

    @Override
    public void appendAssistant(AccountIdentity identity, String runId, int messageSequence, int modelIteration, AssistantMessage message) {
        writes.add("assistant/" + messageSequence + "/" + modelIteration);
    }

    @Override
    public void appendToolResult(AccountIdentity identity, String runId, int messageSequence, int modelIteration,
            int assistantMessageSequence, ToolResultPart result, long durationMs) {
        if (failOnReceipt) throw new IllegalStateException("storage unavailable");
        String origin = result.attributes().getOrDefault("runtime.toolOriginRun", runId);
        writes.add(result.id() + "/" + messageSequence + "/" + modelIteration + "/" + origin + "/" + assistantMessageSequence);
    }

    @Override
    public void finishCompleted(AccountIdentity identity, String runId, int messageSequence, int modelIteration,
            AgentState state, AssistantMessage answer) {
        writes.add("finish/" + messageSequence + "/" + modelIteration);
        this.checkpoint = ConversationTranscript.copyChatState(state);
        this.answer = answer;
        status = ConversationRunStatus.COMPLETED;
    }

    @Override
    public void finishIncomplete(AccountIdentity identity, String runId, ConversationRunStatus status, String note,
            int messageSequence, int modelIteration, AssistantMessage partialMessage) {
        this.status = status;
        answer = partialMessage;
    }
}
