package com.dataagent.app.api;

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
import tools.jackson.databind.JsonNode;
import static org.junit.jupiter.api.Assertions.*;

class ConversationViewMapperTest {
    @Test
    void linksDelegationAndQuestionToTheirOwnRuns() {
        AssistantMessage parent = HistoryMessages.restoreAssistant(1, 2, "",
                List.of(new AssistantMessage.ToolCall("parent", "function", "delegate_agent", "{}")), false);
        AssistantMessage question = HistoryMessages.restoreAssistant(1, 1, "",
                List.of(new AssistantMessage.ToolCall("q", "function", "ask_user", "{}")), false);
        ConversationSnapshot snapshot = new ConversationSnapshot(new ConversationSummary("s", "口径", Instant.EPOCH), List.of(
                new ConversationRun("old", ConversationRunStatus.FAILED, "中断", List.of(question)),
                new ConversationRun("r1", ConversationRunStatus.COMPLETED, null, List.of(parent)),
                new ConversationRun("r2", ConversationRunStatus.COMPLETED, null, List.of(question))),
                new PendingQuestion("q", "核对口径", List.of()), "parent", "r1");
        JsonNode view = ConversationViewMapper.from(snapshot);
        assertEquals("unknown", view.at("/messages/0/parts/0/state").asString());
        assertEquals("pending", view.at("/messages/1/parts/0/state").asString());
        assertEquals("pending", view.at("/messages/2/parts/0/state").asString());
    }


    @Test void showsLatestPlanOnlyAtOrigin() {
        AssistantMessage first = HistoryMessages.restoreAssistant(1, 1, "",
                List.of(new AssistantMessage.ToolCall("c", "function", "write_todos", "{}")), false);
        List<PlanTodo> items = List.of(new PlanTodo("t1","查",TodoStatus.IN_PROGRESS,null));
        ConversationSnapshot snapshot = new ConversationSnapshot(new ConversationSummary("s", "计划", Instant.EPOCH), List.of(
                new ConversationRun("r1", ConversationRunStatus.COMPLETED, null, List.of(first),
                        new ExecutionPlan("p","r1",2,"查",PlanStatus.WAITING_USER,"r1",items)),
                new ConversationRun("r2", ConversationRunStatus.FAILED, "失败", List.of(),
                        new ExecutionPlan("p","r1",5,"查",PlanStatus.STOPPED,null,items)),
                new ConversationRun("r3", ConversationRunStatus.RUNNING, null, List.of(),
                        new ExecutionPlan("p2","r3",1,"查",PlanStatus.RUNNING,null,items))), null);
        JsonNode view = ConversationViewMapper.from(snapshot);
        assertEquals(5, view.at("/messages/0/plan/version").asInt());
        assertTrue(view.at("/messages/1/plan").isMissingNode());
        assertEquals("p2", view.at("/messages/2/plan/planId").asString());
        assertFalse(view.toString().contains("write_todos"));
    }

    @Test void receiptMatchesOriginRunAndAssistantSequence() {
        AssistantMessage.ToolCall call = new AssistantMessage.ToolCall("c1", "function", "git_read", "{}");
        AssistantMessage first = HistoryMessages.restoreAssistant(1, 1, "", List.of(call), false);
        AssistantMessage second = HistoryMessages.restoreAssistant(3, 2, "", List.of(call), false);
        ToolResultPart receipt = new ToolResultPart("c1", "git_read", List.of(TextPart.of("origin-result")), false, null,
                Map.of(ConversationTranscript.TOOL_ORIGIN_RUN, "r1"));
        ToolResponseMessage response = HistoryMessages.restoreToolReceipt(4, 2, 1, receipt, 5L);
        ConversationSnapshot snapshot = new ConversationSnapshot(new ConversationSummary("s1", "test", Instant.EPOCH),
                List.of(new ConversationRun("r1", ConversationRunStatus.COMPLETED, null, List.of(first)),
                        new ConversationRun("r2", ConversationRunStatus.COMPLETED, null, List.of(second, response))), null);
        JsonNode messages = ConversationViewMapper.from(snapshot).path("messages");
        assertEquals("origin-result", messages.get(0).path("parts").get(0).path("tool").path("result").asString());
        assertTrue(messages.get(1).path("parts").get(0).path("tool").path("result").isNull());
        assertEquals("unknown", messages.get(1).path("parts").get(0).path("state").asString());
    }

    @Test void pausedStartWorkflowToolDisplaysAsPendingWithInnerQuestion() {
        AssistantMessage.ToolCall wfCall = new AssistantMessage.ToolCall("call-wf-1", "function", "startWorkFlow",
                "{\"workflow\":\"dbt-modeling\",\"request\":\"改模型\"}");
        AssistantMessage toolMessage = HistoryMessages.restoreAssistant(1, 1, "", List.of(wfCall), false);
        AssistantMessage questionText = HistoryMessages.restoreAssistant(2, 1, "请审阅草稿", List.of(), false);
        PendingQuestion innerQuestion = new PendingQuestion("inner-review-1", "请审阅草稿", List.of(), "review", List.of("commit"), true);
        ConversationSnapshot snapshot = new ConversationSnapshot(
                new ConversationSummary("s1", "test", Instant.EPOCH),
                List.of(new ConversationRun("r1", ConversationRunStatus.COMPLETED, null, List.of(toolMessage, questionText))),
                innerQuestion, "call-wf-1", "r1");

        JsonNode parts = ConversationViewMapper.from(snapshot).path("messages").get(0).path("parts");
        assertEquals("tool", parts.get(0).path("kind").asString());
        assertEquals("call-wf-1", parts.get(0).path("tool").path("id").asString());
        assertEquals("pending", parts.get(0).path("state").asString());
        assertEquals("text", parts.get(1).path("kind").asString());
        assertEquals("请审阅草稿", parts.get(1).path("text").asString());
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

        ConversationSnapshot snapshot = new ConversationSnapshot(
                new ConversationSummary("s1", "test", Instant.EPOCH),
                List.of(new ConversationRun("r1", ConversationRunStatus.COMPLETED, null, List.of(assistant))), null);
        JsonNode parts = ConversationViewMapper.from(snapshot).path("messages").get(0).path("parts");
        assertEquals(3, parts.size());
        assertEquals("reasoning", parts.get(0).path("kind").asString());
        assertEquals(2, parts.get(0).path("iteration").asInt());
        assertEquals("分析指标口径", parts.get(0).path("text").asString());
        assertTrue(parts.get(0).path("tool").isNull());
        assertTrue(parts.get(0).path("state").isNull());
        assertEquals("text", parts.get(1).path("kind").asString());
        assertEquals("tool", parts.get(2).path("kind").asString());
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
        ConversationSnapshot snapshot = new ConversationSnapshot(
                new ConversationSummary("s1", "test", Instant.EPOCH),
                List.of(new ConversationRun("r1", ConversationRunStatus.COMPLETED, null, List.of(assistant))), null);
        JsonNode parts = ConversationViewMapper.from(snapshot).path("messages").get(0).path("parts");
        assertEquals(2, parts.size());
        assertEquals("reasoning", parts.get(0).path("kind").asString());
        assertEquals("推理摘要", parts.get(0).path("text").asString());
        assertEquals("text", parts.get(1).path("kind").asString());
    }

    @Test
    void handlesEmptyAssistantMessageWithoutNullPointerException() {
        AssistantMessage empty = HistoryMessages.restoreAssistant(1, 1, "", List.of(), false);
        AssistantMessage reasoningOnly = HistoryMessages.restoreAssistant(2, 2, List.of("仅思考"), "", List.of(), true);
        ConversationSnapshot snapshot = new ConversationSnapshot(
                new ConversationSummary("s1", "test", Instant.EPOCH),
                List.of(new ConversationRun("r1", ConversationRunStatus.FAILED, "中断", List.of(empty, reasoningOnly))), null);
        JsonNode parts = ConversationViewMapper.from(snapshot).path("messages").get(0).path("parts");
        assertEquals(1, parts.size());
        assertEquals("reasoning", parts.get(0).path("kind").asString());
        assertEquals("仅思考", parts.get(0).path("text").asString());
    }
}
