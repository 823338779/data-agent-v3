package com.dataagent.app.api;

import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.persistence.*;
import com.dataagent.persistence.service.HistoryMessages;
import com.dataagent.runtime.helper.ConversationTranscript;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import tools.jackson.databind.JsonNode;
import static org.junit.jupiter.api.Assertions.*;

class ConversationViewMapperTest {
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
}
