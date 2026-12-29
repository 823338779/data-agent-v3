package com.dataagent.runtime.agent;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.agent.RunContext;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.tool.ToolBatchOrigin;
import com.dataagent.runtime.helper.ConversationTranscript;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.part.ToolResultPart;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RunPersistenceTest {

    private final RunContext context = new RunContext(new AccountIdentity(UUID.randomUUID()), "s", "r2", Map.of());
    private final RunState state = new RunState();
    private final AgentLoopState chatState = new AgentLoopState(List.of());
    private final ToolBatchOrigin origin = new ToolBatchOrigin("r1", 5);
    private final ToolResultPart receipt = ConversationTranscript.toolResult(new ToolCall("c1", "function", "echo", "{}"), "ok");

    @Test
    void writesAssistantToolAndTerminalStatesWithoutMutatingRunState() {
        RecordingConversationStore store = new RecordingConversationStore();
        RunPersistence persistence = new RunPersistence(store);
        state.advanceSequence();
        state.nextModelIteration();
        state.appendPartialText("部分");
        AssistantMessage answer = new AssistantMessage("答案");
        persistence.appendAssistant(context, state, answer);
        persistence.appendTool(context, state, origin, receipt, 3);
        persistence.finishCompleted(context, state, chatState, answer, null);
        assertEquals(List.of("assistant/2/1", "c1/2/1/r1/5", "finish/2/1"), store.writes);
        assertSame(answer, store.answer);
        assertEquals(ConversationRunStatus.COMPLETED, store.status);
        persistence.finishIncomplete(context, state, ConversationRunStatus.FAILED, "失败");
        assertEquals(ConversationRunStatus.FAILED, store.status);
        assertEquals("部分", store.answer.getText());
        assertEquals(2, state.nextSequence());
        assertEquals("部分", state.partialAssistantMessage().getText());
        assertDoesNotThrow(() -> new RunPersistence(null));
    }

    @Test
    void failedWriteLeavesSequenceAndPartialTextUnchanged() {
        RecordingConversationStore store = new RecordingConversationStore();
        store.failOnReceipt = true;
        RunPersistence persistence = new RunPersistence(store);
        state.appendPartialText("保留");
        assertThrows(IllegalStateException.class, () -> persistence.appendTool(context, state, origin, receipt, 0));
        assertEquals(1, state.nextSequence());
        assertEquals("保留", state.partialAssistantMessage().getText());
        assertTrue(store.writes.isEmpty());
    }

    @Test
    void locatedAddsOriginRunOnlyAcrossRunsWithoutMutatingOriginal() {
        RunPersistence persistence = new RunPersistence(null);
        assertSame(receipt, persistence.located("r1", receipt, origin));
        ToolResultPart located = persistence.located("r2", receipt, origin);
        assertNotSame(receipt, located);
        assertEquals("r1", located.attributes().get(ConversationTranscript.TOOL_ORIGIN_RUN));
        assertFalse(receipt.attributes().containsKey(ConversationTranscript.TOOL_ORIGIN_RUN));
    }

    @Test
    void appendToolAndFinishIncompleteRunUninterruptiblyAndRestoreInterruptFlag() {
        RecordingConversationStore store = new RecordingConversationStore();
        RunPersistence persistence = new RunPersistence(store);
        try {
            Thread.currentThread().interrupt();
            persistence.appendTool(context, state, origin, receipt, 0);
            assertTrue(Thread.currentThread().isInterrupted());
            persistence.finishIncomplete(context, state, ConversationRunStatus.FAILED, "失败");
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        assertFalse(store.interruptedDuringReceipt);
        assertFalse(store.interruptedDuringIncomplete);
        assertEquals(List.of("c1/1/0/r1/5"), store.writes);
        assertEquals(ConversationRunStatus.FAILED, store.status);
    }
}
