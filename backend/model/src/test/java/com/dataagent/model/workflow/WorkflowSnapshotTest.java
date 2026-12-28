package com.dataagent.model.workflow;

import com.dataagent.model.agent.AgentState;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.tool.BatchStopSignal;
import com.dataagent.model.tool.StopBatchResult;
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
    void snapshotTracksDirectAndAgentWaitingWithoutActiveVisitId() {
        WorkflowSnapshot started = WorkflowSnapshot.start("demo", 1, "spec", Map.of("k", "v"));
        assertEquals(10, WorkflowSnapshot.class.getRecordComponents().length);
        assertNull(started.activeAgentName());
        assertNull(started.pendingQuestion());

        PendingQuestion direct = new PendingQuestion("h1", "确认？", List.of());
        WorkflowSnapshot humanWait = started.withDirectQuestion(direct);
        assertEquals(direct, humanWait.pendingQuestion());

        AgentState agentState = new AgentState(List.of(), started.businessData());
        WorkflowSnapshot agentWait = started.withAgent("planner", agentState);
        assertEquals("planner", agentWait.activeAgentName());
        assertNull(agentWait.directQuestion());

        WorkflowPauseCommit pause = new WorkflowPauseCommit(started, humanWait);
        assertSame(started, pause.current());
        assertSame(humanWait, pause.next());
    }

    @Test
    void stopBatchResultImplementsToolExecutionResultAndAgentStateTracksStopCode() {
        ToolResultPart receipt = new ToolResultPart("c1", "ods_query", List.of(TextPart.of("err")), true, null, Map.of());
        BatchStopSignal signal = new BatchStopSignal("ODS_SOURCE_REQUIRED", "已跳过", true);
        ToolExecutionResult result = new StopBatchResult(receipt, signal);
        assertInstanceOf(StopBatchResult.class, result);

        AgentState state = new AgentState(List.of());
        assertNull(state.getStopCode());
        state.setStopCode("ODS_SOURCE_REQUIRED");
        assertEquals("ODS_SOURCE_REQUIRED", state.getStopCode());
    }
}
