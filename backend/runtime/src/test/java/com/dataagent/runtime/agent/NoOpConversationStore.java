package com.dataagent.runtime.agent;

import java.util.List;
import java.util.Optional;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.chat.QuestionReply;
import com.dataagent.model.persistence.CheckpointState;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.persistence.ConversationSnapshot;
import com.dataagent.model.persistence.ConversationSummary;
import com.dataagent.model.persistence.RunStartContext;
import com.dataagent.model.workflow.WorkflowBinding;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.runtime.persistence.ConversationStore;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;

final class NoOpConversationStore implements ConversationStore {

    @Override
    public RunStartContext begin(AccountIdentity identity, String sessionId, UserMessage question, QuestionReply questionReply) {
        throw new UnsupportedOperationException();
    }

    @Override
    public WorkflowBinding startWorkflow(AccountIdentity identity, String sessionId, String runId, WorkflowSnapshot initial) {
        throw new UnsupportedOperationException();
    }

    @Override
    public WorkflowBinding startWorkflow(AccountIdentity identity, String sessionId, String runId, WorkflowSnapshot initial,
            int messageSequence, int modelIteration, int assistantMessageSequence, List<ToolResultPart> receipts) {
        throw new UnsupportedOperationException();
    }

    @Override
    public WorkflowBinding advanceWorkflow(AccountIdentity identity, String runId, WorkflowBinding current, WorkflowSnapshot next) {
        throw new UnsupportedOperationException();
    }

    @Override
    public void finishWorkflow(AccountIdentity identity, String runId, WorkflowBinding current, WorkflowSnapshot next,
            CheckpointState publicState, int messageSequence, int modelIteration, AssistantMessage publicAnswer) {
    }

    @Override
    public void finishWorkflowIncomplete(AccountIdentity identity, String runId, WorkflowBinding current,
            ConversationRunStatus status, String note, int messageSequence, int modelIteration) {
    }

    @Override
    public void rejectWorkflowResume(AccountIdentity identity, String runId, WorkflowBinding current, String note) {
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
            CheckpointState state, AssistantMessage answer) {
    }

    @Override
    public void finishIncomplete(AccountIdentity identity, String runId, ConversationRunStatus status, String note,
            int messageSequence, int modelIteration, AssistantMessage partialMessage) {
    }

    @Override
    public List<ConversationSummary> recent(AccountIdentity identity) {
        return List.of();
    }

    @Override
    public Optional<ConversationSnapshot> snapshot(AccountIdentity identity, String sessionId) {
        return Optional.empty();
    }

    @Override
    public void rename(AccountIdentity identity, String sessionId, String title) {
    }

    @Override
    public void clear(AccountIdentity identity, String sessionId) {
    }
}
