package com.dataagent.persistence.service;

import com.alibaba.fastjson2.JSONObject;
import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.chat.PendingBatchMode;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.chat.QuestionReply;
import com.dataagent.model.tool.ToolBatchOrigin;
import com.dataagent.model.workflow.PausedAgentNode;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.persistence.entity.ChatCheckpointEntity;
import com.dataagent.persistence.mapper.ChatCheckpointMapper;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PendingToolBatchCodecTest {

    private static final AssistantMessage.ToolCall SEARCH_CALL = new AssistantMessage.ToolCall("call-1", "function", "git_search", "{}");
    private static final AssistantMessage.ToolCall ASK_USER_CALL = new AssistantMessage.ToolCall("call-2", "function", "ask_user",
            "{\"question\":\"选哪个分支？\"}");
    private static final AssistantMessage.ToolCall READ_CALL = new AssistantMessage.ToolCall("call-3", "function", "git_read", "{}");

    @Test
    void askUserPendingBatchRoundTripsWithExplicitMode() {
        PendingToolBatch batch = PendingToolBatch.awaitingUserAnswer(question(), List.of(), new ToolBatchOrigin("run-1", 3));
        JSONObject stored = CheckpointJsonCodec.readObject(CheckpointJsonCodec.write(CheckpointJsonCodec.encodePendingBatch(batch)));
        assertEquals(Set.of("mode", "question", "completedPrefix", "originRunId",
                "originAssistantSequence", "fromWorkflowInstanceId"), stored.keySet());
        assertEquals("AWAITING_USER_ANSWER", stored.getString("mode"));
        assertEquals(Set.of("toolCallId", "question", "options", "kind", "actions", "allowFreeText"),
                stored.getJSONObject("question").keySet());
        assertTrue(stored.getJSONObject("question").getBooleanValue("allowFreeText"));
        assertEquals("run-1", stored.getString("originRunId"));
        assertEquals(3, stored.getIntValue("originAssistantSequence"));
        assertNull(stored.getString("fromWorkflowInstanceId"));

        AgentLoopState restored = new AgentLoopState(List.of());
        CheckpointJsonCodec.restorePendingBatch(restored, stored);
        assertEquals(PendingBatchMode.AWAITING_USER_ANSWER, restored.getPendingToolBatch().mode());
        assertEquals(question(), restored.pendingQuestion());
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
    void workflowPauseRoundTripsWithExplicitModeAndSnapshotOmitsAnswerKey() {
        ToolResultPart first = new ToolResultPart("call-1", "git_search", List.of(TextPart.of("失败")), true, null, Map.of());
        PendingToolBatch batch = PendingToolBatch.awaitingWorkflow(List.of(first), new ToolBatchOrigin("run-1", 3), "wf-42");

        JSONObject stored = CheckpointJsonCodec.readObject(CheckpointJsonCodec.write(CheckpointJsonCodec.encodePendingBatch(batch)));
        AgentLoopState restored = new AgentLoopState(List.of(batchMessage(Map.of())));
        CheckpointJsonCodec.restorePendingBatch(restored, stored);

        PendingToolBatch decoded = restored.getPendingToolBatch();
        assertEquals(Set.of("mode", "completedPrefix", "originRunId",
                "originAssistantSequence", "fromWorkflowInstanceId"), stored.keySet());
        assertEquals(PendingBatchMode.AWAITING_WORKFLOW, decoded.mode());
        assertNull(decoded.pendingQuestion());
        assertEquals(1, decoded.completedReceipts().size());
        assertEquals("call-1", decoded.completedReceipts().get(0).id());
        assertTrue(decoded.completedReceipts().get(0).isError());
        assertEquals("失败", decoded.completedReceipts().get(0).toToolResponse().responseData());
        assertEquals(new ToolBatchOrigin("run-1", 3), decoded.origin());
        assertEquals("wf-42", decoded.fromWorkflowInstanceId());
        assertTrue(decoded.isWorkflowPause());

        WorkflowSnapshot snapshot = WorkflowSnapshot.start("demo", 1, "review", Map.of("spec", "s1"))
                .withHumanQuestion(question(), Map.of("spec", "s1"));
        JSONObject wfJson = CheckpointJsonCodec.readObject(WorkflowInstancePersistenceService.encodeSnapshot(snapshot));
        assertEquals(Set.of("node", "visitId", "data", "activeReact", "directQuestion"), wfJson.keySet());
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
        PendingToolBatch batch = PendingToolBatch.awaitingUserAnswer(question(), List.of(), new ToolBatchOrigin("run-1", 1));
        AgentLoopState node = new AgentLoopState(List.of(batchMessage(Map.of())));
        node.setLoopIteration(2);
        node.setPendingToolBatch(batch);
        WorkflowSnapshot snapshot = new WorkflowSnapshot("instance", 3, "dbt-modeling", 1, "plan", "visit-1",
                Map.of(), new PausedAgentNode("planner", node), null);

        WorkflowSnapshot decoded = WorkflowInstancePersistenceService.decodeSnapshot("instance", 3, "dbt-modeling", 1,
                WorkflowInstancePersistenceService.encodeSnapshot(snapshot));

        assertEquals("planner", decoded.pausedAgent().agentName());
        assertEquals(PendingBatchMode.AWAITING_USER_ANSWER, decoded.pausedAgent().agentState().getPendingToolBatch().mode());
        assertEquals(new ToolBatchOrigin("run-1", 1), decoded.pausedAgent().agentState().getPendingToolBatch().origin());
        assertEquals(question(), decoded.pendingQuestion());
    }

    @Test
    void workflowFrameEncodesWithoutDuplicatedPending() {
        AgentLoopState state = new AgentLoopState(List.of(batchMessage(Map.of())));
        state.setLoopIteration(100);
        state.setPendingToolBatch(PendingToolBatch.awaitingUserAnswer(question(), List.of(), new ToolBatchOrigin("run-1", 1)));
        WorkflowSnapshot snapshot = new WorkflowSnapshot("instance", 3, "demo", 2, "plan", "visit",
                Map.of(), new PausedAgentNode("planner", state), null);

        String stored = WorkflowInstancePersistenceService.encodeSnapshot(snapshot);
        JSONObject json = CheckpointJsonCodec.readObject(stored);
        assertEquals(Set.of("node", "visitId", "data", "activeReact", "directQuestion"), json.keySet());
        assertEquals(Set.of("agentName", "iterations", "messages", "pendingBatch"),
                json.getJSONObject("activeReact").keySet());
        assertNull(json.get("directQuestion"));

        WorkflowSnapshot decoded = WorkflowInstancePersistenceService.decodeSnapshot("instance", 3, "demo", 2, stored);
        assertEquals("instance", decoded.instanceId());
        assertEquals(3L, decoded.instanceVersion());
        assertEquals(100, decoded.pausedAgent().agentState().getLoopIteration());
        assertEquals(PendingBatchMode.AWAITING_USER_ANSWER, decoded.pausedAgent().agentState().getPendingToolBatch().mode());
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
