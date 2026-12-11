package com.dataagent.runtime.helper;

import com.dataagent.model.agent.AgentState;
import com.dataagent.model.persistence.AgentExecutionState;
import com.dataagent.model.persistence.CheckpointState;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ConversationTranscriptStateTest {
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
