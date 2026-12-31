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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PendingToolBatchTest {

    @Test
    void pendingBatchModeIsRemovedAndAwaitingToolResultMatchesNonAskUserCall() {
        assertThrows(ClassNotFoundException.class, () -> Class.forName("com.dataagent.model.chat.PendingBatchMode"));

        PendingToolBatch batch = PendingToolBatch.awaitingToolResult(List.of(), new ToolBatchOrigin("run-1", 2));
        AssistantMessage assistant = AssistantMessage.builder()
                .toolCalls(List.of(new ToolCall("call-wf-1", "function", "startWorkFlow", "{\"workflow\":\"dbt\",\"request\":\"改模型\"}")))
                .build();

        assertNull(batch.pendingQuestion());
        assertEquals("run-1", batch.origin().runId());
        assertEquals(2, batch.origin().assistantMessageSequence());
        assertEquals("call-wf-1", batch.pausedToolCall(assistant).id());
    }

    @Test
    void awaitingToolResultRejectsAskUserWithoutPendingQuestion() {
        PendingToolBatch batch = PendingToolBatch.awaitingToolResult(List.of(), new ToolBatchOrigin("run-1", 2));
        AssistantMessage assistant = AssistantMessage.builder()
                .toolCalls(List.of(new ToolCall("call-ask-1", "function", "ask_user", "{\"question\":\"请确认\"}")))
                .build();

        assertThrows(IllegalStateException.class, () -> batch.pausedToolCall(assistant));
    }

    @Test
    void awaitingUserAnswerMatchesBothAskUserAndStartWorkflowConfirmationByToolCallId() {
        PendingQuestion askQuestion = new PendingQuestion("call-ask-1", "请确认", List.of());
        PendingToolBatch askBatch = PendingToolBatch.awaitingUserAnswer(askQuestion, List.of(), new ToolBatchOrigin("run-1", 2));
        AssistantMessage askAssistant = AssistantMessage.builder()
                .toolCalls(List.of(new ToolCall("call-ask-1", "function", "ask_user", "{\"question\":\"请确认\"}")))
                .build();
        assertEquals("call-ask-1", askBatch.pausedToolCall(askAssistant).id());

        PendingQuestion confirmQuestion = new PendingQuestion("call-wf-1", "确认启动工作流？", List.of(),
                "startWorkflow", List.of("confirmWorkflow", "cancelWorkflow"));
        PendingToolBatch confirmBatch = PendingToolBatch.awaitingUserAnswer(confirmQuestion, List.of(), new ToolBatchOrigin("run-1", 3));
        AssistantMessage wfAssistant = AssistantMessage.builder()
                .toolCalls(List.of(new ToolCall("call-wf-1", "function", "startWorkFlow", "{\"workflow\":\"dbt\",\"request\":\"改模型\"}")))
                .build();
        assertEquals("call-wf-1", confirmBatch.pausedToolCall(wfAssistant).id());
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
        assertThrows(NullPointerException.class, () -> PendingToolBatch.awaitingToolResult(List.of(), null));
    }
}
