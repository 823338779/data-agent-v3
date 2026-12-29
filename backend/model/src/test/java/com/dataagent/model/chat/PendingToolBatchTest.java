package com.dataagent.model.chat;

import com.dataagent.model.tool.ToolBatchOrigin;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PendingToolBatchTest {

    @Test
    void verifyAgainstAllowsStartWorkflowWithoutCopyingTheQuestion() {
        PendingToolBatch batch = new PendingToolBatch(null, List.of(), List.of("startWorkFlow"), new ToolBatchOrigin("run-1", 2), "wf-1");
        AssistantMessage assistant = AssistantMessage.builder()
                .toolCalls(List.of(new ToolCall("call-wf-1", "function", "startWorkFlow", "{\"workflow\":\"dbt\",\"request\":\"改模型\"}")))
                .build();

        assertTrue(batch.isWorkflowPause());
        assertFalse(batch.isRetryAfterAnswer());
        assertEquals("run-1", batch.origin().runId());
        assertEquals(2, batch.origin().assistantMessageSequence());
        assertDoesNotThrow(() -> batch.verifyAgainst(assistant));
    }

    @Test
    void verifyAgainstRejectsAskUserWhenWorkflowPauseIsSet() {
        PendingToolBatch batch = new PendingToolBatch(null, List.of(), List.of("ask_user"), new ToolBatchOrigin("run-1", 2), "wf-1");
        AssistantMessage assistant = AssistantMessage.builder()
                .toolCalls(List.of(new ToolCall("call-ask-1", "function", "ask_user", "{\"question\":\"请确认\"}")))
                .build();

        assertThrows(IllegalStateException.class, () -> batch.verifyAgainst(assistant));
    }

    @Test
    void verifyAgainstAllowsAskUserWhenNotWorkflowPause() {
        PendingQuestion question = new PendingQuestion("call-ask-1", "请确认", List.of());
        PendingToolBatch batch = new PendingToolBatch(question, List.of(), List.of("ask_user"), new ToolBatchOrigin("run-1", 2), null);
        AssistantMessage assistant = AssistantMessage.builder()
                .toolCalls(List.of(new ToolCall("call-ask-1", "function", "ask_user", "{\"question\":\"请确认\"}")))
                .build();

        assertFalse(batch.isWorkflowPause());
        assertDoesNotThrow(() -> batch.verifyAgainst(assistant));
    }

    @Test
    void retryAfterAnswerHasNeitherQuestionNorWorkflow() {
        ToolResultPart completed = new ToolResultPart("call-0", "ask_user", List.of(TextPart.of("ok")), false, null, Map.of());
        PendingToolBatch batch = new PendingToolBatch(null, List.of(completed), List.of("ask_user", "search"), new ToolBatchOrigin("run-origin", 5));
        assertFalse(batch.isWorkflowPause());
        assertTrue(batch.isRetryAfterAnswer());
    }

    @Test
    void withOriginSequenceUpdatesAssistantMessageSequence() {
        PendingQuestion question = new PendingQuestion("call-ask-1", "请确认", List.of());
        PendingToolBatch original = new PendingToolBatch(question, List.of(), List.of("ask_user"), new ToolBatchOrigin("run-1", 2));

        PendingToolBatch updated = original.withOriginSequence(5);

        assertEquals(new ToolBatchOrigin("run-1", 5), updated.origin());
    }
}
