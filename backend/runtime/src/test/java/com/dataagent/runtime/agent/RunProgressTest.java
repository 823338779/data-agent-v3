package com.dataagent.runtime.agent;

import com.dataagent.model.tool.BatchStopSignal;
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
}
