package com.dataagent.runtime.helper;

import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.tool.ToolBatchOrigin;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;

import org.springframework.ai.chat.messages.part.MediaPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.content.Media;
import org.springframework.util.MimeTypeUtils;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConversationTranscriptStateTest {
    @Test
    void agentLoopStateSupportsAppendReplaceAndDeepCopyCheckpoint() {
        AgentLoopState state = new AgentLoopState(List.of(new UserMessage("hello")));
        state.appendMessage(new AssistantMessage("hi"));
        assertEquals(2, state.messages().size());

        List<String> originalItems = new ArrayList<>(List.of("v1"));
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("items", originalItems);
        Map<String, Object> copiedValues = ConversationTranscript.copyValues(Map.of("draft", entry));

        AgentLoopState snapshot = ConversationTranscript.copyState(state);
        originalItems.add("v2");
        state.replaceMessages(List.of(new UserMessage("replaced")));

        assertEquals(1, state.messages().size());
        assertEquals(2, snapshot.messages().size());
        @SuppressWarnings("unchecked")
        Map<String, Object> copiedDraft = (Map<String, Object>) copiedValues.get("draft");
        @SuppressWarnings("unchecked")
        List<String> copiedItems = (List<String>) copiedDraft.get("items");
        assertEquals(List.of("v1"), copiedItems);
    }

    @Test
    @SuppressWarnings("unchecked")
    void restoredStateDoesNotMutateCheckpointMessages() {
        List<String> metadataItems = new ArrayList<>(List.of("original"));
        UserMessage message = UserMessage.builder().text("hello").metadata(Map.of("items", metadataItems)).build();
        AgentLoopState checkpoint = new AgentLoopState(List.of(message));

        AgentLoopState restored = ConversationTranscript.copyChatState(checkpoint);
        ((List<String>) restored.messages().get(0).getMetadata().get("items")).add("changed");
        restored.appendMessage(new UserMessage("next"));

        assertEquals(List.of("original"), metadataItems);
        assertEquals(1, checkpoint.messages().size());
        assertEquals(2, restored.messages().size());
    }

    @Test
    void pendingReceiptMediaIsIndependent() {
        AgentLoopState source = new AgentLoopState(List.of());
        source.setLoopIteration(7);
        Media media = Media.builder().mimeType(MimeTypeUtils.IMAGE_PNG).data(new byte[]{1, 2}).build();
        MediaPart originalMedia = new MediaPart(media, null, Map.of());
        ToolResultPart error = new ToolResultPart("read", "read", List.of(originalMedia), true, null, Map.of());
        source.setPendingToolBatch(new PendingToolBatch(new PendingQuestion("ask", "继续？", List.of()),
                List.of(error), List.of("read", "ask_user"), new ToolBatchOrigin("original", 3)));

        AgentLoopState copy = ConversationTranscript.copyState(source);
        assertEquals(7, copy.getLoopIteration());
        assertEquals(0, ConversationTranscript.copyChatState(source).getLoopIteration());
        ((byte[]) originalMedia.media().getData())[0] = 9;

        ToolResultPart saved = copy.getPendingToolBatch().completedReceipts().get(0);
        assertTrue(saved.isError());
        assertArrayEquals(new byte[]{1, 2}, (byte[]) ((MediaPart) saved.content().get(0)).media().getData());
    }
}
