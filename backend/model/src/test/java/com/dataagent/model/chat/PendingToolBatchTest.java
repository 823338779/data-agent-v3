package com.dataagent.model.chat;

import com.dataagent.model.tool.ToolBatchOrigin;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PendingToolBatchTest {

    @Test
    void workflowPauseCanResumeButCannotClaimAChatAnswer() {
        PendingToolBatch batch = new PendingToolBatch(null, List.of(), List.of("startWorkFlow"), new ToolBatchOrigin("run-1", 2), "wf-1");
        AssistantMessage assistant = AssistantMessage.builder()
                .toolCalls(List.of(new ToolCall("call-wf-1", "function", "startWorkFlow", "{\"workflow\":\"dbt\",\"request\":\"改模型\"}")))
                .build();

        assertTrue(batch.isWorkflowPause());
        assertFalse(batch.hasRemainingToolsAfterAnswer());
        assertEquals("run-1", batch.origin().runId());
        assertEquals(2, batch.origin().assistantMessageSequence());
        assertEquals("call-wf-1", batch.verifyForResume(assistant).id());
        assertThrows(IllegalStateException.class, () -> batch.verifyForAnswerClaim(assistant));
    }

    @Test
    void resumeRejectsAskUserWhenWorkflowPauseIsSet() {
        PendingToolBatch batch = new PendingToolBatch(null, List.of(), List.of("ask_user"), new ToolBatchOrigin("run-1", 2), "wf-1");
        AssistantMessage assistant = AssistantMessage.builder()
                .toolCalls(List.of(new ToolCall("call-ask-1", "function", "ask_user", "{\"question\":\"请确认\"}")))
                .build();

        assertThrows(IllegalStateException.class, () -> batch.verifyForResume(assistant));
    }

    @Test
    void pendingAskUserCanClaimAnAnswerAndResume() {
        PendingQuestion question = new PendingQuestion("call-ask-1", "请确认", List.of());
        PendingToolBatch batch = new PendingToolBatch(question, List.of(), List.of("ask_user"), new ToolBatchOrigin("run-1", 2), null);
        AssistantMessage assistant = AssistantMessage.builder()
                .toolCalls(List.of(new ToolCall("call-ask-1", "function", "ask_user", "{\"question\":\"请确认\"}")))
                .build();

        assertFalse(batch.isWorkflowPause());
        assertEquals("call-ask-1", batch.verifyForAnswerClaim(assistant).id());
        assertEquals("call-ask-1", batch.verifyForResume(assistant).id());
    }

    @Test
    void claimAndResumeRequireThePendingAskUserAtTheNextPosition() {
        PendingQuestion question = new PendingQuestion("ask", "请确认", List.of());
        PendingToolBatch batch = new PendingToolBatch(question, List.of(), List.of("ask_user"), new ToolBatchOrigin("run-1", 2));
        AssistantMessage assistant = AssistantMessage.builder().toolCalls(List.of(
                new ToolCall("other", "function", "ask_user", "{}"),
                new ToolCall("ask", "function", "ask_user", "{}"))).build();

        assertThrows(IllegalStateException.class, () -> batch.verifyForAnswerClaim(assistant));
        assertThrows(IllegalStateException.class, () -> batch.verifyForResume(assistant));
    }

    @Test
    void answeredBatchCanResumeButCannotClaimAnotherAnswer() {
        ToolResultPart completed = new ToolResultPart("call-0", "ask_user", List.of(TextPart.of("ok")), false, null, Map.of());
        PendingToolBatch batch = new PendingToolBatch(null, List.of(completed), List.of("ask_user", "search"), new ToolBatchOrigin("run-origin", 5));
        assertFalse(batch.isWorkflowPause());
        assertTrue(batch.hasRemainingToolsAfterAnswer());
        AssistantMessage assistant = AssistantMessage.builder().toolCalls(List.of(
                new ToolCall("call-0", "function", "ask_user", "{}"),
                new ToolCall("call-1", "function", "search", "{}"))).build();

        assertThrows(IllegalStateException.class, () -> batch.verifyForAnswerClaim(assistant));
        assertEquals("call-1", batch.verifyForResume(assistant).id());
    }

    @Test
    void resumeAfterAnswerStillChecksReceiptIdsAndRemainingCalls() {
        ToolResultPart answer = new ToolResultPart("ask", "ask_user", List.of(TextPart.of("ok")), false, null, Map.of());
        PendingToolBatch batch = new PendingToolBatch(null, List.of(answer), List.of("ask_user", "search"), new ToolBatchOrigin("run-1", 2));
        AssistantMessage mismatch = AssistantMessage.builder().toolCalls(List.of(
                new ToolCall("other", "function", "ask_user", "{}"),
                new ToolCall("next", "function", "search", "{}"))).build();
        AssistantMessage finished = AssistantMessage.builder().toolCalls(List.of(
                new ToolCall("ask", "function", "ask_user", "{}"))).build();

        assertThrows(IllegalStateException.class, () -> batch.verifyForResume(mismatch));
        assertThrows(IllegalStateException.class, () -> batch.verifyForResume(finished));
    }

    @Test
    void withOriginSequenceUpdatesAssistantMessageSequence() {
        PendingQuestion question = new PendingQuestion("call-ask-1", "请确认", List.of());
        PendingToolBatch original = new PendingToolBatch(question, List.of(), List.of("ask_user"), new ToolBatchOrigin("run-1", 2));

        PendingToolBatch updated = original.withOriginSequence(5);

        assertEquals(new ToolBatchOrigin("run-1", 5), updated.origin());
    }
}
