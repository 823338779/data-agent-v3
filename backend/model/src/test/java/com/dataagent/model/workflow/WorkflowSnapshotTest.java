package com.dataagent.model.workflow;

import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.tool.BatchStopSignal;
import com.dataagent.model.tool.StopBatchResult;
import com.dataagent.model.tool.ToolBatchOrigin;
import com.dataagent.model.tool.ToolExecutionResult;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

class WorkflowSnapshotTest {
    @Test
    void snapshotTracksHumanAndPausedAgentWaitingWithoutDummyAgentState() {
        WorkflowSnapshot started = WorkflowSnapshot.start("demo", 1, "spec", Map.of("k", "v"));
        assertEquals(10, WorkflowSnapshot.class.getRecordComponents().length);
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
        agentState.setPendingToolBatch(new PendingToolBatch(agentQuestion, List.of(), List.of("ask_user"), new ToolBatchOrigin("r1", 1)));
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
}
