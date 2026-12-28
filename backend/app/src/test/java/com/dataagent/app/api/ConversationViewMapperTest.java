package com.dataagent.app.api;

import com.dataagent.model.api.ConversationHistoryResponse;
import com.dataagent.model.api.ConversationMessagePartView;
import com.dataagent.model.api.ConversationMessageView;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.plan.*;
import com.dataagent.model.persistence.*;
import com.dataagent.persistence.service.HistoryMessages;
import com.dataagent.runtime.helper.ConversationTranscript;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.messages.part.OpaquePayload;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import static org.junit.jupiter.api.Assertions.*;

class ConversationViewMapperTest {
    @Test void returnsOnlySelectedOds() {
        ConversationHistoryView snapshot = new ConversationHistoryView(
                new ConversationSummary("s", "订单", Instant.EPOCH), List.of(), null);
        snapshot.setOdsBinding(new com.dataagent.model.ods.OdsBinding(
                java.util.UUID.randomUUID(), 1L, "店铺", "ods_shop", false));
        assertEquals(snapshot.getOdsBinding(), ConversationViewMapper.from(snapshot).odsBinding());
    }

    @Test
    void linksDelegationAndQuestionToTheirOwnRuns() {
        AssistantMessage parent = HistoryMessages.restoreAssistant(1, 2, "",
                List.of(new AssistantMessage.ToolCall("parent", "function", "delegate_agent", "{}")), false);
        AssistantMessage question = HistoryMessages.restoreAssistant(1, 1, "",
                List.of(new AssistantMessage.ToolCall("q", "function", "ask_user", "{}")), false);
        ConversationHistoryView snapshot = new ConversationHistoryView(new ConversationSummary("s", "口径", Instant.EPOCH), List.of(
                new ConversationRun("old", ConversationRunStatus.FAILED, "中断", List.of(question)),
                new ConversationRun("r1", ConversationRunStatus.COMPLETED, null, List.of(parent)),
                new ConversationRun("r2", ConversationRunStatus.COMPLETED, null, List.of(question))),
                new PendingQuestion("q", "核对口径", List.of()), "parent", "r1");
        ConversationHistoryResponse view = ConversationViewMapper.from(snapshot);
        assertEquals("unknown", view.messages().get(0).parts().get(0).state());
        assertEquals("pending", view.messages().get(1).parts().get(0).state());
        assertEquals("pending", view.messages().get(2).parts().get(0).state());
    }

    @Test void showsLatestPlanOnlyAtOrigin() {
        AssistantMessage first = HistoryMessages.restoreAssistant(1, 1, "",
                List.of(new AssistantMessage.ToolCall("c", "function", "write_todos", "{}")), false);
        List<PlanTodo> items = List.of(new PlanTodo("t1","查",TodoStatus.IN_PROGRESS,null));
        ConversationHistoryView snapshot = new ConversationHistoryView(new ConversationSummary("s", "计划", Instant.EPOCH), List.of(
                new ConversationRun("r1", ConversationRunStatus.COMPLETED, null, List.of(first),
                        new ExecutionPlan("p","r1",2,"查",PlanStatus.WAITING_USER,"r1",items)),
                new ConversationRun("r2", ConversationRunStatus.FAILED, "失败", List.of(),
                        new ExecutionPlan("p","r1",5,"查",PlanStatus.STOPPED,null,items)),
                new ConversationRun("r3", ConversationRunStatus.RUNNING, null, List.of(),
                        new ExecutionPlan("p2","r3",1,"查",PlanStatus.RUNNING,null,items))), null);
        ConversationHistoryResponse view = ConversationViewMapper.from(snapshot);
        assertEquals(5, view.messages().get(0).plan().version());
        assertNull(view.messages().get(1).plan());
        assertEquals("p2", view.messages().get(2).plan().planId());
        assertTrue(view.messages().stream().filter(m -> m.parts() != null)
                .flatMap(m -> m.parts().stream())
                .noneMatch(p -> p.tool() != null && "write_todos".equals(p.tool().getToolName())));
    }

    @Test void receiptMatchesOriginRunAndAssistantSequence() {
        AssistantMessage.ToolCall call = new AssistantMessage.ToolCall("c1", "function", "git_read", "{}");
        AssistantMessage first = HistoryMessages.restoreAssistant(1, 1, "", List.of(call), false);
        AssistantMessage second = HistoryMessages.restoreAssistant(3, 2, "", List.of(call), false);
        ToolResultPart receipt = new ToolResultPart("c1", "git_read", List.of(TextPart.of("origin-result")), false, null,
                Map.of(ConversationTranscript.TOOL_ORIGIN_RUN, "r1"));
        ToolResponseMessage response = HistoryMessages.restoreToolReceipt(4, 2, 1, receipt, 5L);
        ConversationHistoryView snapshot = new ConversationHistoryView(new ConversationSummary("s1", "test", Instant.EPOCH),
                List.of(new ConversationRun("r1", ConversationRunStatus.COMPLETED, null, List.of(first)),
                        new ConversationRun("r2", ConversationRunStatus.COMPLETED, null, List.of(second, response))), null);
        List<ConversationMessageView> messages = ConversationViewMapper.from(snapshot).messages();
        assertEquals("origin-result", messages.get(0).parts().get(0).tool().getResultText());
        assertNull(messages.get(1).parts().get(0).tool().getResultText());
        assertEquals("unknown", messages.get(1).parts().get(0).state());
    }

    @Test void pausedStartWorkflowToolDisplaysAsPendingWithInnerQuestion() {
        AssistantMessage.ToolCall wfCall = new AssistantMessage.ToolCall("call-wf-1", "function", "startWorkFlow",
                "{\"workflow\":\"dbt-modeling\",\"request\":\"改模型\"}");
        AssistantMessage toolMessage = HistoryMessages.restoreAssistant(1, 1, "", List.of(wfCall), false);
        AssistantMessage questionText = HistoryMessages.restoreAssistant(2, 1, "请审阅草稿", List.of(), false);
        PendingQuestion innerQuestion = new PendingQuestion("inner-review-1", "请审阅草稿", List.of(), "review", List.of("commit"), true);
        ConversationHistoryView snapshot = new ConversationHistoryView(
                new ConversationSummary("s1", "test", Instant.EPOCH),
                List.of(new ConversationRun("r1", ConversationRunStatus.COMPLETED, null, List.of(toolMessage, questionText))),
                innerQuestion, "call-wf-1", "r1");

        List<ConversationMessagePartView> parts = ConversationViewMapper.from(snapshot).messages().get(0).parts();
        assertEquals("tool", parts.get(0).kind());
        assertEquals("call-wf-1", parts.get(0).tool().getToolCallId());
        assertEquals("pending", parts.get(0).state());
        assertEquals("text", parts.get(1).kind());
        assertEquals("请审阅草稿", parts.get(1).text());
    }

    @Test
    void mapsReasoningPartBeforeTextAndToolAndStripsOpaqueMetadata() {
        AssistantMessage.ToolCall call = new AssistantMessage.ToolCall("c1", "function", "git_read", "{}");
        AssistantMessage assistant = HistoryMessages.restoreAssistant(1, 2,
                List.of("分析指标口径"), "最终回答", List.of(call), false);
        List<ReasoningPart> storedReasoning = assistant.getParts().stream()
                .filter(ReasoningPart.class::isInstance).map(ReasoningPart.class::cast).toList();
        assertEquals(1, storedReasoning.size());
        assertNull(storedReasoning.get(0).payload());
        assertTrue(storedReasoning.get(0).attributes().isEmpty());

        ConversationHistoryView snapshot = new ConversationHistoryView(
                new ConversationSummary("s1", "test", Instant.EPOCH),
                List.of(new ConversationRun("r1", ConversationRunStatus.COMPLETED, null, List.of(assistant))), null);
        List<ConversationMessagePartView> parts = ConversationViewMapper.from(snapshot).messages().get(0).parts();
        assertEquals(3, parts.size());
        assertEquals("reasoning", parts.get(0).kind());
        assertEquals(2, parts.get(0).iteration());
        assertEquals("分析指标口径", parts.get(0).text());
        assertNull(parts.get(0).tool());
        assertNull(parts.get(0).state());
        assertEquals("text", parts.get(1).kind());
        assertEquals("tool", parts.get(2).kind());
    }

    @Test
    void mapsSummaryReasoningPartWhenTextIsNull() {
        ReasoningPart summaryOnly = new ReasoningPart(null, "推理摘要",
                new OpaquePayload("openai", "encrypted", "secret"), Map.of("k", "v"));
        AssistantMessage assistant = AssistantMessage.builder()
                .parts(List.of(summaryOnly, TextPart.of("回答")))
                .properties(Map.of(HistoryMessages.MESSAGE_SEQUENCE, 1, HistoryMessages.MODEL_ITERATION, 1,
                        HistoryMessages.PARTIAL_CONTENT, false))
                .build();
        ConversationHistoryView snapshot = new ConversationHistoryView(
                new ConversationSummary("s1", "test", Instant.EPOCH),
                List.of(new ConversationRun("r1", ConversationRunStatus.COMPLETED, null, List.of(assistant))), null);
        List<ConversationMessagePartView> parts = ConversationViewMapper.from(snapshot).messages().get(0).parts();
        assertEquals(2, parts.size());
        assertEquals("reasoning", parts.get(0).kind());
        assertEquals("推理摘要", parts.get(0).text());
        assertEquals("text", parts.get(1).kind());
    }

    @Test
    void handlesEmptyAssistantMessageWithoutNullPointerException() {
        AssistantMessage empty = HistoryMessages.restoreAssistant(1, 1, "", List.of(), false);
        AssistantMessage reasoningOnly = HistoryMessages.restoreAssistant(2, 2, List.of("仅思考"), "", List.of(), true);
        ConversationHistoryView snapshot = new ConversationHistoryView(
                new ConversationSummary("s1", "test", Instant.EPOCH),
                List.of(new ConversationRun("r1", ConversationRunStatus.FAILED, "中断", List.of(empty, reasoningOnly))), null);
        List<ConversationMessagePartView> parts = ConversationViewMapper.from(snapshot).messages().get(0).parts();
        assertEquals(1, parts.size());
        assertEquals("reasoning", parts.get(0).kind());
        assertEquals("仅思考", parts.get(0).text());
    }
}
