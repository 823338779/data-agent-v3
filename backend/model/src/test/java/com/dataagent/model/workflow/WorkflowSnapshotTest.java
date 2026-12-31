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
    void modelsExposeLinkedSnapshotContractsWithoutLoopIterationOrClaimedWorkflowDuplication() {
        assertEquals(List.of("context", "restoredChatState"),
                Arrays.stream(AcceptedRun.class.getRecordComponents()).map(RecordComponent::getName).toList());
        assertEquals(List.of("pauseCommit"),
                Arrays.stream(ChatTurnResult.class.getRecordComponents()).map(RecordComponent::getName).toList());
        assertTrue(Arrays.stream(AgentLoopState.class.getDeclaredFields())
                .noneMatch(field -> "loopIteration".equals(field.getName())));
        assertThrows(ClassNotFoundException.class, () -> Class.forName("com.dataagent.model.chat.UserAnswer"));
        assertThrows(ClassNotFoundException.class, () -> Class.forName("com.dataagent.model.chat.PendingBatchMode"));

        WorkflowSnapshot started = WorkflowSnapshot.start("demo", 1, "spec", Map.of("k", "v"));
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
        assertNull(ChatTurnResult.completed().pauseCommit());
        assertSame(pause, ChatTurnResult.awaitingWorkflow(pause).pauseCommit());

        AssistantMessage batchMsg = AssistantMessage.builder().toolCalls(List.of(
                new AssistantMessage.ToolCall("c1", "function", "echo", "{}"),
                new AssistantMessage.ToolCall("c2", "function", "startWorkFlow", "{}"))).build();
        ToolResultPart c1Receipt = new ToolResultPart("c1", "echo", List.of(TextPart.of("ok")), false, null, Map.of());
        PendingToolBatch wfBatch = PendingToolBatch.awaitingToolResult(List.of(c1Receipt), new ToolBatchOrigin("run-1", 1));
        assertNull(wfBatch.pendingQuestion());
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
    void agentLoopStateTraversesActiveWorkflowSnapshotChainForPendingQuestion() {
        AgentLoopState state = new AgentLoopState(List.of());
        assertFalse(state.inWorkflow());
        assertNull(state.getActiveWorkflow());
        assertNull(state.activeWorkflowInstanceId());
        assertNull(state.pendingQuestion());

        PendingQuestion confirm = new PendingQuestion("wf-call-1", "确认启动？", List.of(),
                "startWorkflow", List.of("confirmWorkflow", "cancelWorkflow"));
        state.setPendingToolBatch(PendingToolBatch.awaitingUserAnswer(confirm, List.of(), new ToolBatchOrigin("run-1", 1)));
        assertFalse(state.inWorkflow());
        assertNull(state.activeWorkflowInstanceId());
        assertEquals(confirm, state.pendingQuestion());

        WorkflowSnapshot running = WorkflowSnapshot.start("demo", 1, "explore", Map.of("request", "查口径"));
        state.setPendingToolBatch(PendingToolBatch.awaitingToolResult(List.of(), new ToolBatchOrigin("run-1", 1)));
        state.setActiveWorkflow(running);
        assertTrue(state.inWorkflow());
        assertSame(running, state.getActiveWorkflow());
        assertEquals(running.instanceId(), state.activeWorkflowInstanceId());
        assertNull(state.pendingQuestion());

        PendingQuestion subAgentQuestion = new PendingQuestion("sub-ask-1", "选择时间字段？", List.of("a", "b"));
        AgentLoopState subAgentState = new AgentLoopState(List.of());
        subAgentState.setPendingToolBatch(PendingToolBatch.awaitingUserAnswer(subAgentQuestion, List.of(), new ToolBatchOrigin("run-2", 1)));
        WorkflowSnapshot pausedOnSubAgent = running.withPausedAgent("explorer", subAgentState, running.variables());
        state.setActiveWorkflow(pausedOnSubAgent);
        assertEquals(subAgentQuestion, state.pendingQuestion());

        PendingQuestion humanReview = new PendingQuestion("rev-1", "请审阅草稿", List.of(), "review", List.of("commit"));
        WorkflowSnapshot pausedOnHuman = running.withHumanQuestion(humanReview, running.variables());
        state.setActiveWorkflow(pausedOnHuman);
        assertEquals(humanReview, state.pendingQuestion());

        state.setActiveWorkflow(null);
        state.setPendingToolBatch(null);
        assertFalse(state.inWorkflow());
        assertNull(state.activeWorkflowInstanceId());
        assertNull(state.pendingQuestion());
    }
}
