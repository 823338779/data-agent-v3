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
    void verifyAgainstAllowsStartWorkflowWithInnerQuestionId() {
        PendingQuestion innerQuestion = new PendingQuestion("inner-q-1", "请审阅草稿", List.of(), "review", List.of("commit"), true);
        PendingToolBatch batch = new PendingToolBatch(innerQuestion, List.of(), List.of("startWorkFlow"), new ToolBatchOrigin("run-1", 2), "wf-1");
        AssistantMessage assistant = AssistantMessage.builder()
                .toolCalls(List.of(new ToolCall("call-wf-1", "function", "startWorkFlow", "{\"workflow\":\"dbt\",\"request\":\"改模型\"}")))
                .build();

        assertTrue(batch.isWorkflowPause());
        assertEquals("run-1", batch.origin().runId());
        assertEquals(2, batch.origin().assistantMessageSequence());
        assertDoesNotThrow(() -> batch.verifyAgainst(assistant));
    }

    @Test
    void verifyAgainstRejectsAskUserWhenWorkflowPauseIsSet() {
        PendingQuestion innerQuestion = new PendingQuestion("call-ask-1", "请确认", List.of());
        PendingToolBatch batch = new PendingToolBatch(innerQuestion, List.of(), List.of("ask_user"), new ToolBatchOrigin("run-1", 2), "wf-1");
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
    void withWorkflowQuestionPreservesBatchOriginAndWorkflowId() {
        ToolResultPart completed = new ToolResultPart("call-0", "search", List.of(TextPart.of("ok")), false, null, Map.of());
        PendingQuestion first = new PendingQuestion("q-1", "第一个问题", List.of());
        PendingQuestion second = new PendingQuestion("q-2", "第二个问题", List.of(), "review", List.of("commit"), true);
        PendingToolBatch original = new PendingToolBatch(first, List.of(completed), List.of("search", "startWorkFlow"), new ToolBatchOrigin("run-origin", 5), "wf-42");

        PendingToolBatch updated = original.withWorkflowQuestion(second);

        assertEquals(second, updated.pendingQuestion());
        assertEquals(List.of(completed), updated.completedReceipts());
        assertEquals(List.of("search", "startWorkFlow"), updated.allowedToolNames());
        assertEquals(new ToolBatchOrigin("run-origin", 5), updated.origin());
        assertEquals("wf-42", updated.fromWorkflowInstanceId());
    }

    @Test
    void withOriginSequenceUpdatesAssistantMessageSequence() {
        PendingQuestion question = new PendingQuestion("call-ask-1", "请确认", List.of());
        PendingToolBatch original = new PendingToolBatch(question, List.of(), List.of("ask_user"), new ToolBatchOrigin("run-1", 2));

        PendingToolBatch updated = original.withOriginSequence(5);

        assertEquals(new ToolBatchOrigin("run-1", 5), updated.origin());
    }
}
