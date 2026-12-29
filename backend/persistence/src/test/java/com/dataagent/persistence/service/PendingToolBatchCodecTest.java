package com.dataagent.persistence.service;

import com.alibaba.fastjson2.JSONObject;
import com.dataagent.model.agent.AgentState;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.tool.ToolBatchOrigin;
import com.dataagent.model.workflow.WorkflowSnapshot;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
    void fixedWireKeysSurviveRenaming() {
        PendingToolBatch batch = new PendingToolBatch(question(), List.of(), null, new ToolBatchOrigin("run-1", 3), "wf-1");
        JSONObject stored = CheckpointJsonCodec.readObject(CheckpointJsonCodec.write(CheckpointJsonCodec.encodePendingBatch(batch)));
        assertEquals(Set.of("question", "completedPrefix", "allowedToolNames", "originRunId",
                "originAssistantSequence", "workflowInstanceId"), stored.keySet());
        assertEquals(Set.of("toolCallId", "question", "options", "kind", "actions", "allowFreeText"),
                stored.getJSONObject("question").keySet());
        assertTrue(stored.getJSONObject("question").getBooleanValue("allowFreeText"));
        assertEquals("run-1", stored.getString("originRunId"));
        assertEquals(3, stored.getIntValue("originAssistantSequence"));
        assertEquals("wf-1", stored.getString("workflowInstanceId"));
        assertNull(stored.get("allowedToolNames"));
    }

    @Test
    void workflowAnswerRoundTripsCleanly() {
        String fixture = """
                {"node":"plan","visitId":"visit-1","data":{},"activeReact":null,"directQuestion":null,
                 "answer":{"feedback":{"toolCallId":"call-2","action":"revise"},
                           "text":"改日期口径","receivedAt":"2026-12-10T01:00:00Z"}}
                """;
        WorkflowSnapshot decoded = WorkflowInstancePersistenceService.decodeSnapshot("instance", 3, "dbt-modeling", 1, fixture);
        assertEquals("改日期口径", decoded.answer().answerText());
        assertEquals("revise", decoded.answer().questionReply().selectedAction());
        JSONObject answerJson = CheckpointJsonCodec.readObject(WorkflowInstancePersistenceService.encodeSnapshot(decoded)).getJSONObject("answer");
        assertEquals(Set.of("feedback", "text", "receivedAt"), answerJson.keySet());
        assertEquals(Set.of("toolCallId", "action"), answerJson.getJSONObject("feedback").keySet());
    }

    @Test
    void roundTripKeepsEveryBreakpointFieldIncludingWorkflowInstanceId() {
        PendingToolBatch batch = new PendingToolBatch(question(),
                List.of(new ToolResultPart("call-1", "git_search", List.of(TextPart.of("失败")), true, null, Map.of())),
                List.of("git_search", "startWorkFlow", "git_read"), new ToolBatchOrigin("run-1", 3), "wf-42");

        JSONObject stored = CheckpointJsonCodec.readObject(CheckpointJsonCodec.write(CheckpointJsonCodec.encodePendingBatch(batch)));
        AgentState restored = new AgentState(List.of(batchMessage(Map.of())));
        CheckpointJsonCodec.restorePendingBatch(restored, stored);

        PendingToolBatch decoded = restored.getPendingToolBatch();
        assertEquals(question(), decoded.pendingQuestion());
        assertEquals(1, decoded.completedReceipts().size());
        assertEquals("call-1", decoded.completedReceipts().get(0).id());
        assertTrue(decoded.completedReceipts().get(0).isError());
        assertEquals("失败", decoded.completedReceipts().get(0).toToolResponse().responseData());
        assertEquals(List.of("git_search", "startWorkFlow", "git_read"), decoded.allowedToolNames());
        assertEquals(new ToolBatchOrigin("run-1", 3), decoded.origin());
        assertEquals("wf-42", decoded.workflowInstanceId());
        assertTrue(decoded.isWorkflowPause());
    }

    @Test
    void workflowFrameRoundTripKeepsPendingBatch() {
        PendingToolBatch batch = new PendingToolBatch(question(), List.of(), List.of("ask_user"), new ToolBatchOrigin("run-1", 1));
        AgentState node = new AgentState(List.of(batchMessage(Map.of())));
        node.setAgentIteration(2);
        node.setPendingToolBatch(batch);
        WorkflowSnapshot snapshot = new WorkflowSnapshot("instance", 3, "dbt-modeling", 1, "plan", "visit-1", node, "planner", null, null);

        WorkflowSnapshot decoded = WorkflowInstancePersistenceService.decodeSnapshot("instance", 3, "dbt-modeling", 1, WorkflowInstancePersistenceService.encodeSnapshot(snapshot));

        assertEquals(batch.allowedToolNames(), decoded.nodeState().getPendingToolBatch().allowedToolNames());
        assertEquals(new ToolBatchOrigin("run-1", 1), decoded.nodeState().getPendingToolBatch().origin());
        assertEquals(question(), decoded.pendingQuestion());
    }

    @Test
    void workflowFrameEncodesWithoutDuplicatedPending() {
        AgentState state = new AgentState(List.of(batchMessage(Map.of())));
        state.setAgentIteration(100);
        state.setPendingToolBatch(new PendingToolBatch(question(), List.of(), List.of(), new ToolBatchOrigin("run-1", 1)));
        WorkflowSnapshot snapshot = new WorkflowSnapshot("instance", 3, "demo", 2, "plan", "visit", state, "planner", null, null);

        String stored = WorkflowInstancePersistenceService.encodeSnapshot(snapshot);
        JSONObject json = CheckpointJsonCodec.readObject(stored);
        assertEquals(Set.of("node", "visitId", "data", "activeReact", "directQuestion", "answer"), json.keySet());
        assertEquals(Set.of("agentName", "iterations", "messages", "pendingBatch"),
                json.getJSONObject("activeReact").keySet());
        assertNull(json.get("directQuestion"));

        WorkflowSnapshot decoded = WorkflowInstancePersistenceService.decodeSnapshot("instance", 3, "demo", 2, stored);
        assertEquals("instance", decoded.instanceId());
        assertEquals(3L, decoded.instanceVersion());
        assertEquals(100, decoded.nodeState().getAgentIteration());
        assertEquals(List.of(), decoded.nodeState().getPendingToolBatch().allowedToolNames());
        assertEquals(decoded.nodeState().pendingQuestion(), decoded.pendingQuestion());
        assertNull(decoded.directQuestion());
    }

    @Test
    void directHumanQuestionRoundTripsWithoutActiveReact() {
        WorkflowSnapshot snapshot = WorkflowSnapshot.start("demo", 1, "review", Map.of("spec", "s1"))
                .withDirectQuestion(question());

        String stored = WorkflowInstancePersistenceService.encodeSnapshot(snapshot);
        JSONObject json = CheckpointJsonCodec.readObject(stored);
        assertNull(json.get("activeReact"));
        assertEquals(question(), CheckpointJsonCodec.decodeQuestion(json.getJSONObject("directQuestion")));

        WorkflowSnapshot decoded = WorkflowInstancePersistenceService.decodeSnapshot(snapshot.instanceId(), 1, "demo", 1, stored);
        assertNull(decoded.activeAgentName());
        assertEquals(question(), decoded.directQuestion());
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
