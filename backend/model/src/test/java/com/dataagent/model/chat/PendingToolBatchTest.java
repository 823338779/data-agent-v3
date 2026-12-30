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
    void workflowPauseMatchesStartWorkflowCall() {
        PendingToolBatch batch = PendingToolBatch.awaitingWorkflow(List.of(), new ToolBatchOrigin("run-1", 2), "wf-1");
        AssistantMessage assistant = AssistantMessage.builder()
                .toolCalls(List.of(new ToolCall("call-wf-1", "function", "startWorkFlow", "{\"workflow\":\"dbt\",\"request\":\"改模型\"}")))
                .build();

        assertTrue(batch.isWorkflowPause());
        assertEquals(PendingBatchMode.AWAITING_WORKFLOW, batch.mode());
        assertEquals("run-1", batch.origin().runId());
        assertEquals(2, batch.origin().assistantMessageSequence());
        assertEquals("call-wf-1", batch.pausedToolCall(assistant).id());
    }

    @Test
    void workflowPauseRejectsAskUserCall() {
        PendingToolBatch batch = PendingToolBatch.awaitingWorkflow(List.of(), new ToolBatchOrigin("run-1", 2), "wf-1");
        AssistantMessage assistant = AssistantMessage.builder()
                .toolCalls(List.of(new ToolCall("call-ask-1", "function", "ask_user", "{\"question\":\"请确认\"}")))
                .build();

        assertThrows(IllegalStateException.class, () -> batch.pausedToolCall(assistant));
    }

    @Test
    void pendingAskUserMatchesExpectedAskUserCall() {
        PendingQuestion question = new PendingQuestion("call-ask-1", "请确认", List.of());
        PendingToolBatch batch = PendingToolBatch.awaitingUserAnswer(question, List.of(), new ToolBatchOrigin("run-1", 2));
        AssistantMessage assistant = AssistantMessage.builder()
                .toolCalls(List.of(new ToolCall("call-ask-1", "function", "ask_user", "{\"question\":\"请确认\"}")))
                .build();

        assertFalse(batch.isWorkflowPause());
        assertEquals(PendingBatchMode.AWAITING_USER_ANSWER, batch.mode());
        assertEquals("call-ask-1", batch.pausedToolCall(assistant).id());
    }

    @Test
    void pausedToolCallRequiresMatchingPrefixAndNextPosition() {
        PendingQuestion question = new PendingQuestion("ask", "请确认", List.of());
        PendingToolBatch batch = PendingToolBatch.awaitingUserAnswer(question, List.of(), new ToolBatchOrigin("run-1", 2));
        AssistantMessage wrongPosition = AssistantMessage.builder().toolCalls(List.of(
                new ToolCall("other", "function", "ask_user", "{}"),
                new ToolCall("ask", "function", "ask_user", "{}"))).build();

        assertThrows(IllegalStateException.class, () -> batch.pausedToolCall(wrongPosition));

        ToolResultPart first = new ToolResultPart("first", "echo", List.of(TextPart.of("ok")), false, null, Map.of());
        PendingToolBatch withPrefix = PendingToolBatch.awaitingUserAnswer(question, List.of(first), new ToolBatchOrigin("run-1", 2));
        AssistantMessage mismatchPrefix = AssistantMessage.builder().toolCalls(List.of(
                new ToolCall("other", "function", "echo", "{}"),
                new ToolCall("ask", "function", "ask_user", "{}"))).build();
        AssistantMessage exhausted = AssistantMessage.builder().toolCalls(List.of(
                new ToolCall("first", "function", "echo", "{}"))).build();

        assertThrows(IllegalStateException.class, () -> withPrefix.pausedToolCall(mismatchPrefix));
        assertThrows(IllegalStateException.class, () -> withPrefix.pausedToolCall(exhausted));
    }

    @Test
    void withOriginSequenceAndWithWorkflowInstanceIdPreserveBatchFields() {
        PendingQuestion question = new PendingQuestion("call-ask-1", "请确认", List.of());
        PendingToolBatch original = PendingToolBatch.awaitingUserAnswer(question, List.of(), new ToolBatchOrigin("run-1", 2));
        PendingToolBatch updated = original.withOriginSequence(5);
        assertEquals(new ToolBatchOrigin("run-1", 5), updated.origin());

        PendingToolBatch wf = PendingToolBatch.awaitingWorkflow(List.of(), new ToolBatchOrigin("run-1", 2), null)
                .withWorkflowInstanceId("wf-9");
        assertEquals("wf-9", wf.fromWorkflowInstanceId());
        assertTrue(wf.isWorkflowPause());
    }
}
