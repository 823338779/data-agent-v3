package com.dataagent.runtime.agent;

import com.dataagent.model.workflow.WorkflowPauseCommit;
import com.dataagent.model.workflow.WorkflowSnapshot;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RunStateTest {
    @Test
    void tracksCursorsAndPartialText() {
        RunState state = new RunState();
        assertEquals(1, state.nextSequence());
        assertEquals(0, state.modelIteration());
        assertNull(state.partialAssistantMessage());
        assertEquals(1, state.nextModelIteration());
        assertEquals(1, state.modelIteration());
        state.advanceSequence();
        assertEquals(2, state.nextSequence());
        state.appendPartialText("你");
        state.appendPartialText("好");
        assertEquals("你好", state.partialAssistantMessage().getText());
        state.clearPartialText();
        assertNull(state.partialAssistantMessage());
    }

    @Test
    void workflowTrackTransitionsFromClaimedToActiveAndPaused() {
        WorkflowSnapshot claimed = WorkflowSnapshot.start("demo", 1, "first", Map.of());
        RunWorkflowTrack track = new RunWorkflowTrack(claimed);
        assertFalse(track.inWorkflow());
        assertSame(claimed, track.requireClaimed(claimed.instanceId()));

        track.enter(claimed);
        assertTrue(track.inWorkflow());
        WorkflowSnapshot advanced = claimed.withVersion(1);
        track.advance(advanced);
        assertSame(advanced, track.active());

        WorkflowPauseCommit pause = new WorkflowPauseCommit(claimed, advanced);
        track.recordPause(pause);
        assertSame(pause, track.pendingPause());

        track.exit();
        assertFalse(track.inWorkflow());
        assertNull(track.active());
    }
}
