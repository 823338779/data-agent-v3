package com.dataagent.persistence.service;

import com.dataagent.model.agent.AgentState;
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
            AgentState state = new AgentState(List.of(message));
            CheckpointJsonCodec.restorePendingBatch(state, stored);
            PendingToolBatch decoded = state.getPendingToolBatch();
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
        AgentState restored = new AgentState(List.of(request));
        CheckpointJsonCodec.restorePendingBatch(restored, stored);
        AssistantMessage normalized = (AssistantMessage) restored.messages().get(0);
        restored.getPendingToolBatch().verifyAgainst(normalized);
        assertEquals("原始引导语", normalized.getText());
        assertEquals(question, restored.getPendingToolBatch().pendingQuestion());
        assertEquals(old.memoryChange(), restored.getPendingToolBatch().memoryChange());
        assertEquals(Set.of("echo", "memory_search", "memory_upsert", "memory_delete"),
                Set.copyOf(restored.getPendingToolBatch().allowedToolNames()));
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
        WorkflowSnapshot decoded = WorkflowInstanceStore.decodeSnapshot("instance", 3, "dbt-modeling", 1, fixture);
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
        AgentState restored = new AgentState(List.of(batchMessage(Map.of())));
        CheckpointJsonCodec.restorePendingBatch(restored, stored);

        PendingToolBatch decoded = restored.getPendingToolBatch();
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

        AgentState restored = new AgentState(messages);
        CheckpointJsonCodec.restorePendingBatch(restored, legacyQuestion);

        PendingToolBatch batch = restored.getPendingToolBatch();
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

        AgentState restored = new AgentState(List.of(batchMessage(Map.of())));
        CheckpointJsonCodec.restorePendingBatch(restored, legacyQuestion);

        assertNull(restored.getPendingToolBatch().allowedToolNames());
        assertNull(restored.getPendingToolBatch().originRunId());
        assertTrue(restored.getPendingToolBatch().completedReceipts().isEmpty());
    }

    @Test
    void legacyWorkflowFrameRestoresPendingBatchFromTopLevelQuestion() {
        JSONObject legacyReactStateJson = JSONObject.of("visitId", "visit-1", "agentName", "planner", "iterations", 2,
                "messages", List.of(CheckpointJsonCodec.encodeMessage(new UserMessage("制定计划")),
                        CheckpointJsonCodec.encodeMessage(batchMessage(legacyMetadata()))));
        String legacyWorkflowSnapshotJson = CheckpointJsonCodec.write(JSONObject.of("node", "plan", "visitId", "visit-1", "data", Map.of("spec", "s"),
                "activeReact", legacyReactStateJson, "pending", legacyQuestionJson(), "answer", null));

        WorkflowSnapshot snapshot = WorkflowInstanceStore.decodeSnapshot("instance", 3, "dbt-modeling", 1, legacyWorkflowSnapshotJson);

        PendingToolBatch batch = snapshot.nodeState().getPendingToolBatch();
        assertEquals(question(), batch.pendingQuestion());
        assertEquals("call-1", batch.completedReceipts().get(0).id());
        assertEquals("run-0", batch.originRunId());
        AssistantMessage cleaned = (AssistantMessage) snapshot.nodeState().messages().get(1);
        assertFalse(cleaned.getMetadata().keySet().stream().anyMatch(key -> key.startsWith("runtime.")));
    }

    @Test
    void workflowFrameRoundTripKeepsPendingBatch() {
        PendingToolBatch batch = new PendingToolBatch(question(), List.of(), List.of("ask_user"), "run-1", 1);
        AgentState node = new AgentState(List.of(batchMessage(Map.of())));
        node.setAgentIteration(2);
        node.setPendingToolBatch(batch);
        WorkflowSnapshot snapshot = new WorkflowSnapshot("instance", 3, "dbt-modeling", 1, "plan", "visit-1", node, "planner", "visit-1", null, null);

        WorkflowSnapshot decoded = WorkflowInstanceStore.decodeSnapshot("instance", 3, "dbt-modeling", 1, WorkflowInstanceStore.encodeSnapshot(snapshot));

        assertEquals(batch.allowedToolNames(), decoded.nodeState().getPendingToolBatch().allowedToolNames());
        assertEquals("run-1", decoded.nodeState().getPendingToolBatch().originRunId());
        assertEquals(question(), decoded.pendingQuestion());
    }

    @Test
    void nodeStateKeepsLegacyKeys() {
        AgentState state = new AgentState(List.of(batchMessage(Map.of())));
        state.setAgentIteration(100);
        state.setPendingToolBatch(new PendingToolBatch(question(), List.of(), List.of(), "run-1", 1));
        WorkflowSnapshot snapshot = new WorkflowSnapshot("instance", 3, "demo", 2, "plan", "visit", state, "planner", "visit", null, null);

        String stored = WorkflowInstanceStore.encodeSnapshot(snapshot);
        JSONObject json = CheckpointJsonCodec.readObject(stored);
        assertEquals(Set.of("node", "visitId", "data", "activeReact", "pending", "answer"), json.keySet());
        assertEquals(Set.of("visitId", "agentName", "iterations", "messages", "pendingBatch"),
                json.getJSONObject("activeReact").keySet());
        assertEquals(question(), CheckpointJsonCodec.decodeQuestion(json.getJSONObject("pending")));

        WorkflowSnapshot decoded = WorkflowInstanceStore.decodeSnapshot("instance", 3, "demo", 2, stored);
        assertEquals("instance", decoded.instanceId());
        assertEquals(3L, decoded.instanceVersion());
        assertEquals(100, decoded.nodeState().getAgentIteration());
        assertEquals(List.of(), decoded.nodeState().getPendingToolBatch().allowedToolNames());
        assertEquals(decoded.nodeState().pendingQuestion(), decoded.pendingQuestion());
        assertNull(decoded.directQuestion());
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
