package com.dataagent.persistence.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.alibaba.fastjson2.JSONObject;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.workflow.WorkflowSnapshot;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;

class PendingToolBatchCodecTest {

    private static final AssistantMessage.ToolCall SEARCH = new AssistantMessage.ToolCall("call-1", "function", "git_search", "{}");
    private static final AssistantMessage.ToolCall ASK = new AssistantMessage.ToolCall("call-2", "function", "ask_user",
            "{\"question\":\"选哪个分支？\"}");
    private static final AssistantMessage.ToolCall READ = new AssistantMessage.ToolCall("call-3", "function", "git_read", "{}");

    @Test
    void roundTripKeepsEveryBreakpointField() {
        PendingToolBatch batch = new PendingToolBatch(question(),
                List.of(new ToolResultPart("call-1", "git_search", List.of(TextPart.of("失败")), true, null, Map.of())),
                List.of("git_search", "ask_user", "git_read"), "run-1", 3);

        JSONObject stored = CheckpointJson.readObject(CheckpointJson.write(CheckpointJson.encodePendingBatch(batch)));
        CheckpointJson.RestoredPending restored = CheckpointJson.decodePendingBatch(stored, List.of(batchMessage(Map.of())));

        PendingToolBatch decoded = restored.batch();
        assertEquals(question(), decoded.question());
        assertEquals(1, decoded.completedPrefix().size());
        assertEquals("call-1", decoded.completedPrefix().get(0).id());
        assertTrue(decoded.completedPrefix().get(0).isError());
        assertEquals("失败", decoded.completedPrefix().get(0).toToolResponse().responseData());
        assertEquals(List.of("git_search", "ask_user", "git_read"), decoded.allowedToolNames());
        assertEquals("run-1", decoded.originRunId());
        assertEquals(3, decoded.originAssistantSequence());
    }

    @Test
    void legacyChatCheckpointMovesBreakpointOutOfAssistantMetadata() {
        JSONObject legacyQuestion = CheckpointJson.readObject(CheckpointJson.write(question()));
        List<Message> messages = List.of(new UserMessage("改模型"), batchMessage(legacyMetadata()));

        CheckpointJson.RestoredPending restored = CheckpointJson.decodePendingBatch(legacyQuestion, messages);

        PendingToolBatch batch = restored.batch();
        assertEquals(question(), batch.question());
        assertEquals("call-1", batch.completedPrefix().get(0).id());
        assertEquals("找到 3 个文件", batch.completedPrefix().get(0).toToolResponse().responseData());
        assertEquals(List.of("git_search", "ask_user", "git_read"), batch.allowedToolNames());
        assertEquals("run-0", batch.originRunId());
        assertEquals(1, batch.originAssistantSequence());
        AssistantMessage cleaned = (AssistantMessage) restored.messages().get(1);
        assertFalse(cleaned.getMetadata().keySet().stream().anyMatch(key -> key.startsWith("runtime.")));
        assertEquals("keep", cleaned.getMetadata().get("custom"));
        assertEquals(3, cleaned.getToolCalls().size());
    }

    @Test
    void legacyChatCheckpointWithoutScopeKeepsScopeMissing() {
        JSONObject legacyQuestion = CheckpointJson.readObject(CheckpointJson.write(question()));

        CheckpointJson.RestoredPending restored = CheckpointJson.decodePendingBatch(legacyQuestion,
                List.of(batchMessage(Map.of())));

        assertNull(restored.batch().allowedToolNames());
        assertNull(restored.batch().originRunId());
        assertTrue(restored.batch().completedPrefix().isEmpty());
    }

    @Test
    void legacyWorkflowFrameRestoresPendingBatchFromTopLevelQuestion() {
        JSONObject react = JSONObject.of("visitId", "visit-1", "agentName", "planner", "iterations", 2,
                "messages", List.of(CheckpointJson.encodeMessage(new UserMessage("制定计划")),
                        CheckpointJson.encodeMessage(batchMessage(legacyMetadata()))));
        String legacy = CheckpointJson.write(JSONObject.of("node", "plan", "visitId", "visit-1", "data", Map.of("spec", "s"),
                "activeReact", react, "pending", question(), "answer", null));

        WorkflowSnapshot snapshot = WorkflowInstanceStore.decodeSnapshot("dbt-modeling", 1, legacy);

        PendingToolBatch batch = snapshot.activeReact().pendingBatch();
        assertEquals(question(), batch.question());
        assertEquals("call-1", batch.completedPrefix().get(0).id());
        assertEquals("run-0", batch.originRunId());
        AssistantMessage cleaned = (AssistantMessage) snapshot.activeReact().messages().get(1);
        assertFalse(cleaned.getMetadata().keySet().stream().anyMatch(key -> key.startsWith("runtime.")));
    }

    @Test
    void workflowFrameRoundTripKeepsPendingBatch() {
        PendingToolBatch batch = new PendingToolBatch(question(), List.of(), List.of("ask_user"), "run-1", 1);
        WorkflowSnapshot.ReactFrame frame = new WorkflowSnapshot.ReactFrame("visit-1", "planner",
                List.of(batchMessage(Map.of())), 2, batch);
        WorkflowSnapshot snapshot = new WorkflowSnapshot("dbt-modeling", 1, "plan", "visit-1", Map.of(), frame, question(), null);

        WorkflowSnapshot decoded = WorkflowInstanceStore.decodeSnapshot("dbt-modeling", 1, WorkflowInstanceStore.encodeSnapshot(snapshot));

        assertEquals(batch.allowedToolNames(), decoded.activeReact().pendingBatch().allowedToolNames());
        assertEquals("run-1", decoded.activeReact().pendingBatch().originRunId());
        assertEquals(question(), decoded.pending());
    }

    private static PendingQuestion question() {
        return new PendingQuestion("call-2", "选哪个分支？", List.of("main", "dev"));
    }

    private static AssistantMessage batchMessage(Map<String, Object> metadata) {
        Map<String, Object> properties = new LinkedHashMap<>(metadata);
        properties.put("custom", "keep");
        return AssistantMessage.builder().toolCalls(List.of(SEARCH, ASK, READ)).properties(properties).build();
    }

    private static Map<String, Object> legacyMetadata() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("runtime.completedToolPrefix",
                List.of(Map.of("id", "call-1", "name", "git_search", "text", "找到 3 个文件", "error", false)));
        metadata.put("runtime.allowedToolNames", List.of("git_search", "ask_user", "git_read"));
        metadata.put("runtime.toolOriginRun", "run-0");
        metadata.put("runtime.toolOriginSequence", 1);
        return metadata;
    }
}
