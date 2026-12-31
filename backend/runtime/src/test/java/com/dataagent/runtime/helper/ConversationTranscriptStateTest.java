package com.dataagent.runtime.helper;

import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.tool.ToolBatchOrigin;
import com.dataagent.model.workflow.WorkflowSnapshot;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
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
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConversationTranscriptStateTest {
    @Test
    void agentLoopStateSupportsAppendReplaceAndDeepCopyCheckpoint() {
        assertTrue(Arrays.stream(ConversationTranscript.class.getDeclaredMethods())
                .map(Method::getName)
                .noneMatch("copyChatState"::equals));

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
    void restoredStateDoesNotMutateCheckpointMessagesOrLinkedWorkflowChain() {
        List<String> metadataItems = new ArrayList<>(List.of("original"));
        UserMessage message = UserMessage.builder().text("hello").metadata(Map.of("items", metadataItems)).build();
        AgentLoopState checkpoint = new AgentLoopState(List.of(message));

        AgentLoopState subAgent = new AgentLoopState(List.of(new UserMessage("sub-task")));
        PendingQuestion subQuestion = new PendingQuestion("sub-q", "选表？", List.of("t1"));
        subAgent.setPendingToolBatch(PendingToolBatch.awaitingUserAnswer(subQuestion, List.of(), new ToolBatchOrigin("r2", 1)));
        List<String> wfItems = new ArrayList<>(List.of("spec-1"));
        WorkflowSnapshot workflow = WorkflowSnapshot.start("demo", 1, "explore", Map.of("items", wfItems))
                .withPausedAgent("explorer", subAgent, Map.of("items", wfItems));
        checkpoint.setPendingToolBatch(PendingToolBatch.awaitingToolResult(List.of(), new ToolBatchOrigin("r1", 1)));
        checkpoint.setActiveWorkflow(workflow);

        AgentLoopState restored = ConversationTranscript.copyState(checkpoint);
        ((List<String>) restored.messages().get(0).getMetadata().get("items")).add("changed");
        restored.appendMessage(new UserMessage("next"));
        ((List<String>) restored.getActiveWorkflow().variables().get("items")).add("spec-2");
        restored.getActiveWorkflow().pausedAgent().agentState().appendMessage(new AssistantMessage("sub-reply"));

        assertEquals(List.of("original"), metadataItems);
        assertEquals(1, checkpoint.messages().size());
        assertEquals(2, restored.messages().size());
        assertNotSame(checkpoint.getActiveWorkflow(), restored.getActiveWorkflow());
        assertEquals(List.of("spec-1"), checkpoint.getActiveWorkflow().variables().get("items"));
        assertEquals(1, checkpoint.getActiveWorkflow().pausedAgent().agentState().messages().size());
        assertEquals(subQuestion, restored.pendingQuestion());
    }

    @Test
    void pendingReceiptMediaIsIndependent() {
        AgentLoopState source = new AgentLoopState(List.of());
        Media media = Media.builder().mimeType(MimeTypeUtils.IMAGE_PNG).data(new byte[]{1, 2}).build();
        MediaPart originalMedia = new MediaPart(media, null, Map.of());
        ToolResultPart error = new ToolResultPart("read", "read", List.of(originalMedia), true, null, Map.of());
        source.setPendingToolBatch(PendingToolBatch.awaitingUserAnswer(new PendingQuestion("ask", "继续？", List.of()),
                List.of(error), new ToolBatchOrigin("original", 3)));

        AgentLoopState copy = ConversationTranscript.copyState(source);
        ((byte[]) originalMedia.media().getData())[0] = 9;

        ToolResultPart saved = copy.getPendingToolBatch().completedReceipts().get(0);
        assertTrue(saved.isError());
        assertArrayEquals(new byte[]{1, 2}, (byte[]) ((MediaPart) saved.content().get(0)).media().getData());
    }
}
