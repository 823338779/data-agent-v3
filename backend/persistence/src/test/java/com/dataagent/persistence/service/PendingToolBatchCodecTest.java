package com.dataagent.persistence.service;

import com.alibaba.fastjson2.JSONObject;
import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.chat.QuestionReply;
import com.dataagent.model.tool.ToolBatchOrigin;
import com.dataagent.model.workflow.PausedAgentNode;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.persistence.entity.ChatCheckpointEntity;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import com.dataagent.persistence.mapper.ChatCheckpointMapper;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PendingToolBatchCodecTest {

    private static final AssistantMessage.ToolCall SEARCH_CALL = new AssistantMessage.ToolCall("call-1", "function", "git_search", "{}");
    private static final AssistantMessage.ToolCall ASK_USER_CALL = new AssistantMessage.ToolCall("call-2", "function", "ask_user",
            "{\"question\":\"选哪个分支？\"}");
    private static final AssistantMessage.ToolCall READ_CALL = new AssistantMessage.ToolCall("call-3", "function", "git_read", "{}");

    @Test
    void fixedWireKeysSurviveRenaming() {
        PendingToolBatch batch = new PendingToolBatch(question(), List.of(), null, new ToolBatchOrigin("run-1", 3));
        JSONObject stored = CheckpointJsonCodec.readObject(CheckpointJsonCodec.write(CheckpointJsonCodec.encodePendingBatch(batch)));
        assertEquals(Set.of("question", "completedPrefix", "allowedToolNames", "originRunId",
                "originAssistantSequence", "fromWorkflowInstanceId"), stored.keySet());
        assertEquals(Set.of("toolCallId", "question", "options", "kind", "actions", "allowFreeText"),
                stored.getJSONObject("question").keySet());
        assertTrue(stored.getJSONObject("question").getBooleanValue("allowFreeText"));
        assertEquals("run-1", stored.getString("originRunId"));
        assertEquals(3, stored.getIntValue("originAssistantSequence"));
        assertNull(stored.getString("fromWorkflowInstanceId"));
        assertNull(stored.get("allowedToolNames"));
    }

    @Test
    void oldQuestionNoLongerRestrictsRepliesToOptions() {
        JSONObject stored = CheckpointJsonCodec.encodeQuestion(new PendingQuestion("q", "继续？", List.of("是", "否")));
        stored.put("allowFreeText", false);
        PendingQuestion decoded = CheckpointJsonCodec.decodeQuestion(stored);
        assertTrue(decoded.allowFreeText());
        assertTrue(decoded.accepts(new QuestionReply("q", null), "继续有什么影响？"));
    }

    @Test
    void answeredChatKeepsNullQuestionForRetry() {
        ToolResultPart answer = new ToolResultPart("call-2", "ask_user", List.of(TextPart.of("main")), false, null, Map.of());
        PendingToolBatch batch = new PendingToolBatch(null, List.of(answer), List.of("ask_user", "git_read"), new ToolBatchOrigin("run-1", 3));
        JSONObject stored = CheckpointJsonCodec.readObject(CheckpointJsonCodec.write(CheckpointJsonCodec.encodePendingBatch(batch)));
        assertTrue(stored.containsKey("question"));
        assertNull(stored.get("question"));
        AgentLoopState restored = new AgentLoopState(List.of());
        CheckpointJsonCodec.restorePendingBatch(restored, stored);
        assertTrue(restored.getPendingToolBatch().hasRemainingToolsAfterAnswer());
        assertEquals(List.of(answer), restored.getPendingToolBatch().completedReceipts());
    }

    @Test
    void restoresWorkflowPauseFromLegacyInstanceId() {
        PendingToolBatch batch = new PendingToolBatch(null, List.of(), null, new ToolBatchOrigin("run-1", 3), "wf-1");
        JSONObject stored = CheckpointJsonCodec.encodePendingBatch(batch);
        stored.put("question", CheckpointJsonCodec.encodeQuestion(question()));
        stored.put("workflowInstanceId", stored.remove("fromWorkflowInstanceId"));
        AgentLoopState restored = new AgentLoopState(List.of());
        CheckpointJsonCodec.restorePendingBatch(restored, stored);
        assertEquals("wf-1", restored.getPendingToolBatch().fromWorkflowInstanceId());
        assertNull(restored.pendingQuestion());
    }

    @Test
    void workflowAnswerRoundTripsCleanly() {
        String fixture = """
                {"node":"plan","visitId":"visit-1","data":{},"activeReact":null,"directQuestion":null,
                 "answer":{"feedback":{"toolCallId":"call-2","action":"revise"},
                           "text":"改日期口径","receivedAt":"2026-12-10T01:00:00Z"}}
                """;
        WorkflowSnapshot decoded = WorkflowInstancePersistenceService.decodeSnapshot("instance", 3, "dbt-modeling", 1, fixture);
        assertNull(decoded.pausedAgent());
        assertEquals("改日期口径", decoded.pendingAnswer().answerText());
        assertEquals("revise", decoded.pendingAnswer().questionReply().selectedAction());
        JSONObject answerJson = CheckpointJsonCodec.readObject(WorkflowInstancePersistenceService.encodeSnapshot(decoded)).getJSONObject("answer");
        assertEquals(Set.of("feedback", "text", "receivedAt"), answerJson.keySet());
        assertEquals(Set.of("toolCallId", "action"), answerJson.getJSONObject("feedback").keySet());
    }

    @Test
    void workflowPauseKeepsBatchAndInstanceIdWithoutQuestion() {
        PendingToolBatch batch = new PendingToolBatch(null,
                List.of(new ToolResultPart("call-1", "git_search", List.of(TextPart.of("失败")), true, null, Map.of())),
                List.of("git_search", "startWorkFlow", "git_read"), new ToolBatchOrigin("run-1", 3), "wf-42");

        JSONObject stored = CheckpointJsonCodec.readObject(CheckpointJsonCodec.write(CheckpointJsonCodec.encodePendingBatch(batch)));
        AgentLoopState restored = new AgentLoopState(List.of(batchMessage(Map.of())));
        CheckpointJsonCodec.restorePendingBatch(restored, stored);

        PendingToolBatch decoded = restored.getPendingToolBatch();
        assertEquals(Set.of("completedPrefix", "allowedToolNames", "originRunId",
                "originAssistantSequence", "fromWorkflowInstanceId"), stored.keySet());
        assertNull(decoded.pendingQuestion());
        assertEquals(1, decoded.completedReceipts().size());
        assertEquals("call-1", decoded.completedReceipts().get(0).id());
        assertTrue(decoded.completedReceipts().get(0).isError());
        assertEquals("失败", decoded.completedReceipts().get(0).toToolResponse().responseData());
        assertEquals(List.of("git_search", "startWorkFlow", "git_read"), decoded.allowedToolNames());
        assertEquals(new ToolBatchOrigin("run-1", 3), decoded.origin());
        assertEquals("wf-42", decoded.fromWorkflowInstanceId());
        assertTrue(decoded.isWorkflowPause());
    }

    @Test
    void legacyChatCheckpointWithNonEmptyOrEmptyBusinessDataDecodesCleanlyAndPutWritesEmptyObject() {
        List<ChatCheckpointEntity> savedRows = new ArrayList<>();
        AtomicReference<ChatCheckpointEntity> existing = new AtomicReference<>();
        ChatCheckpointMapper mapper =
                (ChatCheckpointMapper) Proxy.newProxyInstance(
                        ChatCheckpointMapper.class.getClassLoader(),
                        new Class<?>[]{ChatCheckpointMapper.class},
                        (proxy, method, args) -> switch (method.getName()) {
                            case "selectOne" -> existing.get();
                            case "insert", "updateById" -> {
                                ChatCheckpointEntity entity = (ChatCheckpointEntity) args[0];
                                savedRows.add(entity);
                                existing.set(entity);
                                yield 1;
                            }
                            default -> throw new UnsupportedOperationException(method.getName());
                        });
        ChatCheckpointPersistenceService service = new ChatCheckpointPersistenceService(mapper);

        ChatCheckpointEntity legacyRow = new ChatCheckpointEntity();
        legacyRow.setModelMessagesJson(CheckpointJsonCodec.write(List.of(CheckpointJsonCodec.encodeMessage(batchMessage(Map.of())))));
        legacyRow.setBusinessDataJson("{\"legacy\":\"value\"}");
        AgentLoopState decodedLegacy = service.decode(legacyRow);
        assertEquals(1, decodedLegacy.messages().size());
        assertNull(decodedLegacy.getPendingToolBatch());

        ChatCheckpointEntity emptyRow = new ChatCheckpointEntity();
        emptyRow.setModelMessagesJson(legacyRow.getModelMessagesJson());
        emptyRow.setBusinessDataJson("{}");
        assertEquals(1, service.decode(emptyRow).messages().size());

        UUID userId = UUID.randomUUID();
        service.put(userId, "s1", "r1", decodedLegacy);
        assertEquals("{}", savedRows.get(0).getBusinessDataJson());

        existing.get().setBusinessDataJson("{\"legacy\":\"still-present\"}");
        service.put(userId, "s1", "r2", decodedLegacy);
        assertEquals("{}", savedRows.get(1).getBusinessDataJson());
    }

    @Test
    void workflowFrameRoundTripKeepsPendingBatch() {
        PendingToolBatch batch = new PendingToolBatch(question(), List.of(), List.of("ask_user"), new ToolBatchOrigin("run-1", 1));
        AgentLoopState node = new AgentLoopState(List.of(batchMessage(Map.of())));
        node.setLoopIteration(2);
        node.setPendingToolBatch(batch);
        WorkflowSnapshot snapshot = new WorkflowSnapshot("instance", 3, "dbt-modeling", 1, "plan", "visit-1",
                Map.of(), new PausedAgentNode("planner", node), null, null);

        WorkflowSnapshot decoded = WorkflowInstancePersistenceService.decodeSnapshot("instance", 3, "dbt-modeling", 1,
                WorkflowInstancePersistenceService.encodeSnapshot(snapshot));

        assertEquals("planner", decoded.pausedAgent().agentName());
        assertEquals(batch.allowedToolNames(), decoded.pausedAgent().agentState().getPendingToolBatch().allowedToolNames());
        assertEquals(new ToolBatchOrigin("run-1", 1), decoded.pausedAgent().agentState().getPendingToolBatch().origin());
        assertEquals(question(), decoded.pendingQuestion());
    }

    @Test
    void workflowFrameEncodesWithoutDuplicatedPending() {
        AgentLoopState state = new AgentLoopState(List.of(batchMessage(Map.of())));
        state.setLoopIteration(100);
        state.setPendingToolBatch(new PendingToolBatch(question(), List.of(), List.of(), new ToolBatchOrigin("run-1", 1)));
        WorkflowSnapshot snapshot = new WorkflowSnapshot("instance", 3, "demo", 2, "plan", "visit",
                Map.of(), new PausedAgentNode("planner", state), null, null);

        String stored = WorkflowInstancePersistenceService.encodeSnapshot(snapshot);
        JSONObject json = CheckpointJsonCodec.readObject(stored);
        assertEquals(Set.of("node", "visitId", "data", "activeReact", "directQuestion", "answer"), json.keySet());
        assertEquals(Set.of("agentName", "iterations", "messages", "pendingBatch"),
                json.getJSONObject("activeReact").keySet());
        assertNull(json.get("directQuestion"));

        WorkflowSnapshot decoded = WorkflowInstancePersistenceService.decodeSnapshot("instance", 3, "demo", 2, stored);
        assertEquals("instance", decoded.instanceId());
        assertEquals(3L, decoded.instanceVersion());
        assertEquals(100, decoded.pausedAgent().agentState().getLoopIteration());
        assertEquals(List.of(), decoded.pausedAgent().agentState().getPendingToolBatch().allowedToolNames());
        assertEquals(decoded.pausedAgent().agentState().pendingQuestion(), decoded.pendingQuestion());
        assertNull(decoded.humanQuestion());
    }

    @Test
    void directHumanQuestionRoundTripsWithoutActiveReact() {
        WorkflowSnapshot snapshot = WorkflowSnapshot.start("demo", 1, "review", Map.of("spec", "s1"))
                .withHumanQuestion(question(), Map.of("spec", "s1"));

        String stored = WorkflowInstancePersistenceService.encodeSnapshot(snapshot);
        JSONObject json = CheckpointJsonCodec.readObject(stored);
        assertNull(json.get("activeReact"));
        assertEquals(question(), CheckpointJsonCodec.decodeQuestion(json.getJSONObject("directQuestion")));

        WorkflowSnapshot decoded = WorkflowInstancePersistenceService.decodeSnapshot(snapshot.instanceId(), 1, "demo", 1, stored);
        assertNull(decoded.pausedAgent());
        assertEquals("s1", decoded.variables().get("spec"));
        assertEquals(question(), decoded.humanQuestion());
        assertEquals(question(), decoded.pendingQuestion());
    }

    private static PendingQuestion question() {
        return new PendingQuestion("call-2", "选哪个分支？", List.of("main", "dev"), "review", List.of("commit", "revise"));
    }

    private static AssistantMessage batchMessage(Map<String, Object> metadata) {
        Map<String, Object> properties = new LinkedHashMap<>(metadata);
        properties.put("custom", "keep");
        return AssistantMessage.builder().toolCalls(List.of(SEARCH_CALL, ASK_USER_CALL, READ_CALL)).properties(properties).build();
    }
}
