package com.dataagent.runtime.agent;

import com.dataagent.model.tool.BatchStopSignal;
import com.dataagent.model.workflow.WorkflowPauseCommit;
import com.dataagent.model.workflow.WorkflowSnapshot;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RunProgressTest {
    @Test
    void tracksCursorsPartialOutputAndBatchStopSignal() {
        RunProgress progress = new RunProgress();
        assertEquals(1, progress.nextMessageSequence());
        assertEquals(0, progress.modelCallCount());
        assertNull(progress.partialAssistantMessage());
        assertFalse(progress.rootToolsDisabled());

        assertEquals(1, progress.nextModelCall());
        assertEquals(1, progress.modelCallCount());
        progress.advanceMessageSequence();
        assertEquals(2, progress.nextMessageSequence());

        progress.appendPartialReasoning("思考");
        progress.appendPartialText("你");
        progress.appendPartialText("好");
        assertEquals("你好", progress.partialAssistantMessage().getText());
        progress.clearPartialOutput();
        assertNull(progress.partialAssistantMessage());

        BatchStopSignal signal = new BatchStopSignal("STOP", "跳过", true);
        progress.stopBatch(signal);
        assertSame(signal, progress.batchStopSignal());
        assertTrue(progress.rootToolsDisabled());
    }

    @Test
    void workflowTrackTransitionsFromClaimedToRunningAndPaused() {
        WorkflowSnapshot claimed = WorkflowSnapshot.start("demo", 1, "first", Map.of());
        RunWorkflowTrack track = new RunWorkflowTrack(claimed);
        assertFalse(track.inWorkflow());
        assertSame(claimed, track.requireClaimedForResume(claimed.instanceId()));

        track.enter(claimed);
        assertTrue(track.inWorkflow());
        WorkflowSnapshot advanced = claimed.withVersion(1);
        track.advance(advanced);
        assertSame(advanced, track.runningSnapshot());

        WorkflowPauseCommit pause = new WorkflowPauseCommit(claimed, advanced);
        track.recordPause(pause);
        assertSame(pause, track.pendingPauseCommit());

        track.exit();
        assertFalse(track.inWorkflow());
        assertNull(track.runningSnapshot());
    }
}
