package com.dataagent.runtime.helper;

import com.dataagent.model.agent.AgentState;
import com.dataagent.model.persistence.AgentExecutionState;
import com.dataagent.model.persistence.CheckpointState;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ConversationTranscriptStateTest {
    @Test
    void agentStateSupportsAppendReplaceBusinessDataAndDeepCopyCheckpoint() {
        AgentState state = new AgentState(List.of(new UserMessage("hello")));
        state.appendMessage(new AssistantMessage("hi"));
        assertEquals(2, state.messages().size());

        List<String> originalItems = new ArrayList<>(List.of("v1"));
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("items", originalItems);
        state.getBusinessData().put("draft", entry);

        CheckpointState snapshot = ConversationTranscript.checkpoint(state);
        originalItems.add("v2");
        state.replaceMessages(List.of(new UserMessage("replaced")));

        assertEquals(1, state.messages().size());
        assertEquals(2, snapshot.executionState().messages().size());
        @SuppressWarnings("unchecked")
        Map<String, Object> copiedDraft = (Map<String, Object>) snapshot.businessData().get("draft");
        @SuppressWarnings("unchecked")
        List<String> copiedItems = (List<String>) copiedDraft.get("items");
        assertEquals(List.of("v1"), copiedItems);
    }

    @Test
    @SuppressWarnings("unchecked")
    void restoredStateDoesNotMutateCheckpointMessagesOrBusinessData() {
        List<String> metadataItems = new ArrayList<>(List.of("original"));
        List<String> businessItems = new ArrayList<>(List.of("saved"));
        UserMessage message = UserMessage.builder().text("hello").metadata(Map.of("items", metadataItems)).build();
        CheckpointState checkpoint = new CheckpointState(
                new AgentExecutionState(List.of(message), null), Map.of("items", businessItems));

        AgentState restored = ConversationTranscript.restoreState(checkpoint);
        ((List<String>) restored.messages().get(0).getMetadata().get("items")).add("changed");
        ((List<String>) restored.getBusinessData().get("items")).add("changed");
        restored.appendMessage(new UserMessage("next"));

        assertEquals(List.of("original"), metadataItems);
        assertEquals(List.of("saved"), businessItems);
        assertEquals(1, checkpoint.executionState().messages().size());
        assertEquals(2, restored.messages().size());
    }
}
