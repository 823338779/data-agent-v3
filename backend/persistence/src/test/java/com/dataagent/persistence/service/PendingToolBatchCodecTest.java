package com.dataagent.persistence.service;

import com.dataagent.model.persistence.RestoredToolBatch;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import com.dataagent.model.chat.QuestionReply;
import com.dataagent.model.memory.MemoryChange;
import com.dataagent.model.memory.MemoryItem;
import com.dataagent.model.memory.MemorySnapshot;
import java.util.UUID;

import com.alibaba.fastjson2.JSONObject;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.model.workflow.WorkflowReactState;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;

class PendingToolBatchCodecTest {

    @Test
    void memoryPendingRoundTrip() {
        UUID id = UUID.randomUUID();
        MemorySnapshot old = new MemorySnapshot(new MemoryItem(id, "万元", List.of("金额")), 8);
        MemoryItem next = new MemoryItem(id, "亿元", List.of("金额", "偏好"));
        PendingQuestion question = new PendingQuestion("m1", "确认变更？", List.of(), "memory",
                List.of("confirmMemoryUpdate", "cancelMemory"), false, "confirmation-1");
        for (MemoryChange change : List.of(new MemoryChange("create", null, next),
                new MemoryChange("update", old, next), new MemoryChange("delete", old, null))) {
            String name = "delete".equals(change.operation()) ? "memory_delete" : "memory_upsert";
            AssistantMessage message = AssistantMessage.builder().toolCalls(List.of(
                    new AssistantMessage.ToolCall("m1", "function", name, "{}"))).build();
            PendingToolBatch batch = new PendingToolBatch(question, List.of(), List.of(name), "r1", 1, change);
            JSONObject stored = CheckpointJsonCodec.readObject(CheckpointJsonCodec.write(CheckpointJsonCodec.encodePendingBatch(batch)));
            PendingToolBatch decoded = CheckpointJsonCodec.decodePendingBatch(stored, List.of(message)).batch();
            assertEquals(batch, decoded);
            assertEquals(change, decoded.withOriginSequence(7).memoryChange());
            decoded.verifyAgainst(message);
            AssistantMessage wrongName = AssistantMessage.builder().toolCalls(List.of(
                    new AssistantMessage.ToolCall("m1", "function", "ask_user", "{}"))).build();
            assertThrows(IllegalStateException.class, () -> decoded.verifyAgainst(wrongName));
            assertThrows(IllegalStateException.class, () -> decoded.verifyAgainst(batchMessage(Map.of())));
        }
        AssistantMessage message = AssistantMessage.builder().toolCalls(List.of(
                new AssistantMessage.ToolCall("m1", "function", "memory_upsert", "{}"))).build();
        PendingToolBatch missing = new PendingToolBatch(question, List.of(), List.of("memory_upsert"), "r1", 1);
        assertThrows(IllegalStateException.class, () -> missing.verifyAgainst(message));
    }

    @Test
    void restoresLegacyMemoryProposalAndRemainingCallsWithTheirOwnNames() {
        PendingQuestion question = new PendingQuestion("m1", "确认新增？", List.of(), "memory",
                List.of("confirmMemoryCreate", "cancelMemory"), false, "existing-confirmation");
        MemoryItem item = new MemoryItem(UUID.randomUUID(), "万元", List.of("金额"));
        PendingToolBatch old = new PendingToolBatch(question, List.of(), List.of("echo", "memory"), "r1", 1,
                new MemoryChange("create", null, item));
        AssistantMessage request = AssistantMessage.builder().content("原始引导语").toolCalls(List.of(
                new AssistantMessage.ToolCall("m1", "function", "memory",
                        "{\"action\":\"upsert\",\"content\":\"万元\",\"tags\":[\"金额\"]}"),
                new AssistantMessage.ToolCall("m2", "function", "memory", "{\"action\":\"search\",\"tags\":[\"金额\"]}"),
                new AssistantMessage.ToolCall("m3", "function", "memory", "{\"action\":\"delete\",\"id\":\"" + item.id() + "\"}"),
                new AssistantMessage.ToolCall("m4", "function", "echo", "{}"))).build();
        JSONObject stored = CheckpointJsonCodec.readObject(CheckpointJsonCodec.write(CheckpointJsonCodec.encodePendingBatch(old)));
        RestoredToolBatch restored = CheckpointJsonCodec.decodePendingBatch(stored, List.of(request));
        AssistantMessage normalized = (AssistantMessage) restored.messages().get(0);
        restored.batch().verifyAgainst(normalized);
        assertEquals("原始引导语", normalized.getText());
        assertEquals(question, restored.batch().pendingQuestion());
        assertEquals(old.memoryChange(), restored.batch().memoryChange());
        assertEquals(Set.of("echo", "memory_search", "memory_upsert", "memory_delete"),
                Set.copyOf(restored.batch().allowedToolNames()));
        assertEquals(List.of("memory_upsert", "memory_search", "memory_delete", "echo"), normalized.getToolCalls()
                .stream().map(AssistantMessage.ToolCall::name).toList());
        assertEquals(List.of("m1", "m2", "m3", "m4"), normalized.getToolCalls()
                .stream().map(AssistantMessage.ToolCall::id).toList());
        for (AssistantMessage.ToolCall call : normalized.getToolCalls()) {
            assertFalse(CheckpointJsonCodec.readObject(call.arguments()).containsKey("action"));
        }
    }

    @Test
    void fixedWireKeysSurviveRenaming() {
        PendingToolBatch batch = new PendingToolBatch(question(), List.of(), null, "run-1", 3);
        JSONObject stored = CheckpointJsonCodec.readObject(CheckpointJsonCodec.write(CheckpointJsonCodec.encodePendingBatch(batch)));
        assertEquals(Set.of("question", "completedPrefix", "allowedToolNames", "originRunId",
                "originAssistantSequence"), stored.keySet());
        assertEquals(Set.of("toolCallId", "question", "options", "kind", "actions", "allowFreeText"),
                stored.getJSONObject("question").keySet());
        assertTrue(stored.getJSONObject("question").getBooleanValue("allowFreeText"));
        assertEquals("run-1", stored.getString("originRunId"));
        assertEquals(3, stored.getIntValue("originAssistantSequence"));
        assertNull(stored.get("allowedToolNames"));
    }

    @Test
    void workflowAnswerUsesLegacyKeys() {
        String fixture = """
                {"node":"plan","visitId":"visit-1","data":{},"activeReact":null,"pending":null,
                 "answer":{"feedback":{"toolCallId":"call-2","action":"revise"},
                           "text":"改日期口径","receivedAt":"2026-12-10T01:00:00Z"}}
                """;
        WorkflowSnapshot decoded = WorkflowInstanceStore.decodeSnapshot("dbt-modeling", 1, fixture);
        assertEquals("改日期口径", decoded.answer().answerText());
        assertEquals("revise", decoded.answer().questionReply().selectedAction());
        JSONObject answerJson = CheckpointJsonCodec.readObject(WorkflowInstanceStore.encodeSnapshot(decoded)).getJSONObject("answer");
        assertEquals(Set.of("feedback", "text", "receivedAt"), answerJson.keySet());
        assertEquals(Set.of("toolCallId", "action"), answerJson.getJSONObject("feedback").keySet());
    }

    private static final AssistantMessage.ToolCall SEARCH_CALL = new AssistantMessage.ToolCall("call-1", "function", "git_search", "{}");
    private static final AssistantMessage.ToolCall ASK_USER_CALL = new AssistantMessage.ToolCall("call-2", "function", "ask_user",
            "{\"question\":\"选哪个分支？\"}");
    private static final AssistantMessage.ToolCall READ_CALL = new AssistantMessage.ToolCall("call-3", "function", "git_read", "{}");

    @Test
    void roundTripKeepsEveryBreakpointField() {
        PendingToolBatch batch = new PendingToolBatch(question(),
                List.of(new ToolResultPart("call-1", "git_search", List.of(TextPart.of("失败")), true, null, Map.of())),
                List.of("git_search", "ask_user", "git_read"), "run-1", 3);

        JSONObject stored = CheckpointJsonCodec.readObject(CheckpointJsonCodec.write(CheckpointJsonCodec.encodePendingBatch(batch)));
        RestoredToolBatch restored = CheckpointJsonCodec.decodePendingBatch(stored, List.of(batchMessage(Map.of())));

        PendingToolBatch decoded = restored.batch();
        assertEquals(question(), decoded.pendingQuestion());
        assertEquals(1, decoded.completedReceipts().size());
        assertEquals("call-1", decoded.completedReceipts().get(0).id());
        assertTrue(decoded.completedReceipts().get(0).isError());
        assertEquals("失败", decoded.completedReceipts().get(0).toToolResponse().responseData());
        assertEquals(List.of("git_search", "ask_user", "git_read"), decoded.allowedToolNames());
        assertEquals("run-1", decoded.originRunId());
        assertEquals(3, decoded.originAssistantMessageSequence());
    }

    @Test
    void legacyChatCheckpointMovesBreakpointOutOfAssistantMetadata() {
        JSONObject legacyQuestion = legacyQuestionJson();
        List<Message> messages = List.of(new UserMessage("改模型"), batchMessage(legacyMetadata()));

        RestoredToolBatch restored = CheckpointJsonCodec.decodePendingBatch(legacyQuestion, messages);

        PendingToolBatch batch = restored.batch();
        assertEquals(question(), batch.pendingQuestion());
        assertEquals("call-1", batch.completedReceipts().get(0).id());
        assertEquals("找到 3 个文件", batch.completedReceipts().get(0).toToolResponse().responseData());
        assertEquals(List.of("git_search", "ask_user", "git_read"), batch.allowedToolNames());
        assertEquals("run-0", batch.originRunId());
        assertEquals(1, batch.originAssistantMessageSequence());
        AssistantMessage cleaned = (AssistantMessage) restored.messages().get(1);
        assertFalse(cleaned.getMetadata().keySet().stream().anyMatch(key -> key.startsWith("runtime.")));
        assertEquals("keep", cleaned.getMetadata().get("custom"));
        assertEquals(3, cleaned.getToolCalls().size());
    }

    @Test
    void legacyChatCheckpointWithoutScopeKeepsScopeMissing() {
        JSONObject legacyQuestion = legacyQuestionJson();

        RestoredToolBatch restored = CheckpointJsonCodec.decodePendingBatch(legacyQuestion,
                List.of(batchMessage(Map.of())));

        assertNull(restored.batch().allowedToolNames());
        assertNull(restored.batch().originRunId());
        assertTrue(restored.batch().completedReceipts().isEmpty());
    }

    @Test
    void legacyWorkflowFrameRestoresPendingBatchFromTopLevelQuestion() {
        JSONObject legacyReactStateJson = JSONObject.of("visitId", "visit-1", "agentName", "planner", "iterations", 2,
                "messages", List.of(CheckpointJsonCodec.encodeMessage(new UserMessage("制定计划")),
                        CheckpointJsonCodec.encodeMessage(batchMessage(legacyMetadata()))));
        String legacyWorkflowSnapshotJson = CheckpointJsonCodec.write(JSONObject.of("node", "plan", "visitId", "visit-1", "data", Map.of("spec", "s"),
                "activeReact", legacyReactStateJson, "pending", legacyQuestionJson(), "answer", null));

        WorkflowSnapshot snapshot = WorkflowInstanceStore.decodeSnapshot("dbt-modeling", 1, legacyWorkflowSnapshotJson);

        PendingToolBatch batch = snapshot.activeReactState().pendingToolBatch();
        assertEquals(question(), batch.pendingQuestion());
        assertEquals("call-1", batch.completedReceipts().get(0).id());
        assertEquals("run-0", batch.originRunId());
        AssistantMessage cleaned = (AssistantMessage) snapshot.activeReactState().messages().get(1);
        assertFalse(cleaned.getMetadata().keySet().stream().anyMatch(key -> key.startsWith("runtime.")));
    }

    @Test
    void workflowFrameRoundTripKeepsPendingBatch() {
        PendingToolBatch batch = new PendingToolBatch(question(), List.of(), List.of("ask_user"), "run-1", 1);
        WorkflowReactState frame = new WorkflowReactState("visit-1", "planner",
                List.of(batchMessage(Map.of())), 2, batch);
        WorkflowSnapshot snapshot = new WorkflowSnapshot("dbt-modeling", 1, "plan", "visit-1", Map.of(), frame, question(), null);

        WorkflowSnapshot decoded = WorkflowInstanceStore.decodeSnapshot("dbt-modeling", 1, WorkflowInstanceStore.encodeSnapshot(snapshot));

        assertEquals(batch.allowedToolNames(), decoded.activeReactState().pendingToolBatch().allowedToolNames());
        assertEquals("run-1", decoded.activeReactState().pendingToolBatch().originRunId());
        assertEquals(question(), decoded.pendingQuestion());
    }

    private static PendingQuestion question() {
        return new PendingQuestion("call-2", "选哪个分支？", List.of("main", "dev"), "review", List.of("commit", "revise"));
    }

    private static JSONObject legacyQuestionJson() {
        return JSONObject.of("toolCallId", "call-2", "question", "选哪个分支？",
                "options", List.of("main", "dev"), "kind", "review", "actions", List.of("commit", "revise"));
    }

    private static AssistantMessage batchMessage(Map<String, Object> metadata) {
        Map<String, Object> properties = new LinkedHashMap<>(metadata);
        properties.put("custom", "keep");
        return AssistantMessage.builder().toolCalls(List.of(SEARCH_CALL, ASK_USER_CALL, READ_CALL)).properties(properties).build();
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
