package com.dataagent.model.workflow;

import com.dataagent.model.agent.AcceptedRun;
import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.agent.ChatTurnResult;
import com.dataagent.model.agent.ReactRunResult;
import com.dataagent.model.agent.ReactRunScope;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.tool.BatchStopSignal;
import com.dataagent.model.tool.StartWorkflowResult;
import com.dataagent.model.tool.StopBatchResult;
import com.dataagent.model.tool.ToolBatchOrigin;
import com.dataagent.model.tool.ToolExecutionResult;
import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkflowSnapshotTest {
    @Test
    void snapshotTracksHumanAndPausedAgentWaitingWithoutDummyAgentState() {
        WorkflowSnapshot started = WorkflowSnapshot.start("demo", 1, "spec", Map.of("k", "v"));
        assertEquals(9, WorkflowSnapshot.class.getRecordComponents().length);
        assertNull(started.pausedAgent());
        assertNull(started.humanQuestion());
        assertNull(started.pendingQuestion());
        assertEquals("v", started.variables().get("k"));

        PendingQuestion direct = new PendingQuestion("h1", "确认？", List.of());
        WorkflowSnapshot humanWait = started.withHumanQuestion(direct, Map.of("k", "v2"));
        assertNull(humanWait.pausedAgent());
        assertEquals(direct, humanWait.humanQuestion());
        assertEquals(direct, humanWait.pendingQuestion());
        assertEquals("v2", humanWait.variables().get("k"));

        PendingQuestion agentQuestion = new PendingQuestion("a1", "选表？", List.of());
        AgentLoopState agentState = new AgentLoopState(List.of());
        agentState.setPendingToolBatch(PendingToolBatch.awaitingUserAnswer(agentQuestion, List.of(), new ToolBatchOrigin("r1", 1)));
        WorkflowSnapshot agentWait = started.withPausedAgent("planner", agentState, Map.of("k", "v3"));
        assertEquals("planner", agentWait.pausedAgent().agentName());
        assertSame(agentState, agentWait.pausedAgent().agentState());
        assertNull(agentWait.humanQuestion());
        assertEquals(agentQuestion, agentWait.pendingQuestion());
        assertEquals("v3", agentWait.variables().get("k"));

        WorkflowPauseCommit pause = new WorkflowPauseCommit(started, humanWait);
        assertSame(started, pause.current());
        assertSame(humanWait, pause.next());
    }

    @Test
    void snapshotHasNineComponentsWithoutPendingAnswerAndModelsExposeFlatContracts() {
        assertEquals(List.of("context", "restoredChatState", "claimedWorkflow"),
                Arrays.stream(AcceptedRun.class.getRecordComponents()).map(RecordComponent::getName).toList());
        assertThrows(ClassNotFoundException.class, () -> Class.forName("com.dataagent.model.chat.UserAnswer"));
        WorkflowSnapshot started = WorkflowSnapshot.start("demo", 1, "spec", Map.of("k", "v"));
        assertEquals(9, WorkflowSnapshot.class.getRecordComponents().length);
        ReactRunScope rootScope = ReactRunScope.root();
        assertTrue(rootScope.isRoot());
        assertFalse(rootScope.inWorkflow());
        ReactRunScope nodeScope = ReactRunScope.workflowNode(started);
        assertFalse(nodeScope.isRoot());
        assertTrue(nodeScope.inWorkflow());
        assertEquals("demo", nodeScope.workflowName());
        assertEquals(started.nodeVisitId(), nodeScope.nodeVisitId());

        assertFalse(ReactRunResult.finished().isWorkflowHandoff());
        StartWorkflowResult start = new StartWorkflowResult("demo", "需求");
        assertSame(start, ReactRunResult.handoff(start).workflowHandoff());

        PendingQuestion reviewQ = new PendingQuestion("r1", "审阅", List.of());
        WorkflowPauseCommit pause = new WorkflowPauseCommit(started, started.withHumanQuestion(reviewQ, Map.of()));
        WorkflowExecutionResult paused = WorkflowExecutionResult.paused(pause);
        assertTrue(paused.isPaused());
        assertEquals(started.instanceId(), paused.workflowInstanceId());
        assertSame(reviewQ, ChatTurnResult.awaitingWorkflow(pause).pendingQuestion());

        AssistantMessage batchMsg = AssistantMessage.builder().toolCalls(List.of(
                new AssistantMessage.ToolCall("c1", "function", "echo", "{}"),
                new AssistantMessage.ToolCall("c2", "function", "startWorkFlow", "{}"))).build();
        ToolResultPart c1Receipt = new ToolResultPart("c1", "echo", List.of(TextPart.of("ok")), false, null, Map.of());
        PendingToolBatch wfBatch = PendingToolBatch.awaitingWorkflow(List.of(c1Receipt), new ToolBatchOrigin("run-1", 1), null)
                .withWorkflowInstanceId(started.instanceId());
        assertTrue(wfBatch.isWorkflowPause());
        assertEquals(started.instanceId(), wfBatch.fromWorkflowInstanceId());
        assertEquals("c2", wfBatch.pausedToolCall(batchMsg).id());
    }

    @Test
    void stopBatchResultImplementsToolExecutionResultAndAgentLoopStateTracksStopCode() {
        ToolResultPart receipt = new ToolResultPart("c1", "ods_query", List.of(TextPart.of("err")), true, null, Map.of());
        BatchStopSignal signal = new BatchStopSignal("ODS_SOURCE_REQUIRED", "已跳过", true);
        ToolExecutionResult result = new StopBatchResult(receipt, signal);
        assertInstanceOf(StopBatchResult.class, result);

        AgentLoopState state = new AgentLoopState(List.of());
        assertNull(state.getStopCode());
        state.setStopCode("ODS_SOURCE_REQUIRED");
        assertEquals("ODS_SOURCE_REQUIRED", state.getStopCode());
    }

    @Test
    void agentLoopStateTracksActiveWorkflowSnapshotLifecycle() {
        AgentLoopState state = new AgentLoopState(List.of());
        assertFalse(state.inWorkflow());
        assertNull(state.activeWorkflowInstanceId());
        assertThrows(IllegalStateException.class, () -> state.bindWorkflowInstanceId("wf-1"));

        PendingQuestion ask = new PendingQuestion("ask-1", "确认？", List.of());
        state.setPendingToolBatch(PendingToolBatch.awaitingUserAnswer(ask, List.of(), new ToolBatchOrigin("run-1", 1)));
        assertFalse(state.inWorkflow());
        assertNull(state.activeWorkflowInstanceId());
        assertThrows(IllegalStateException.class, () -> state.bindWorkflowInstanceId("wf-1"));

        state.setPendingToolBatch(PendingToolBatch.awaitingWorkflow(List.of(), new ToolBatchOrigin("run-1", 2), null));
        assertTrue(state.inWorkflow());
        assertNull(state.activeWorkflowInstanceId());
        assertThrows(IllegalArgumentException.class, () -> state.bindWorkflowInstanceId(" "));

        state.bindWorkflowInstanceId("wf-42");
        assertTrue(state.inWorkflow());
        assertEquals("wf-42", state.activeWorkflowInstanceId());
        assertEquals("wf-42", state.getPendingToolBatch().fromWorkflowInstanceId());

        state.setPendingToolBatch(null);
        assertFalse(state.inWorkflow());
        assertNull(state.activeWorkflowInstanceId());
    }
}
