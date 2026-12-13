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

    @Test void legacyPlainTextQuestionStillDisplaysAsPendingTool() {
        PendingQuestion question = new PendingQuestion("q1", "继续？", List.of("是"));
        AssistantMessage message = HistoryMessages.restoreAssistant(1, 1, "继续？", List.of(), false);
        ConversationSnapshot snapshot = new ConversationSnapshot(new ConversationSummary("s1", "test", Instant.EPOCH),
                List.of(new ConversationRun("r1", ConversationRunStatus.COMPLETED, null, List.of(message))), question);
        JsonNode part = ConversationViewMapper.from(snapshot).path("messages").get(0).path("parts").get(0);
        assertEquals("pending", part.path("state").asString());
        assertEquals("q1", part.path("tool").path("id").asString());
        assertEquals("ask_user", part.path("tool").path("name").asString());
    }
}
