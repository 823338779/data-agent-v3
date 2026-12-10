package com.dataagent.app.agent;

import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.QuestionReply;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

class PendingQuestionTest {
    @Test void matchesReplyUsingOnlyToolCallId() {
        JsonMapper json = JsonMapper.builder().build();
        PendingQuestion question = json.readValue("""
                {"toolCallId":"call_1","question":"哪周？","options":["上周"]}
                """, PendingQuestion.class);
        QuestionReply correct = json.readValue("""
                {"toolCallId":"call_1"}
                """, QuestionReply.class);
        QuestionReply stale = json.readValue("""
                {"toolCallId":"call_0"}
                """, QuestionReply.class);

        assertThat(question.accepts(correct, "上周")).isTrue();
        assertThat(question.matches(stale)).isFalse();
        assertThat(json.valueToTree(question).has("interruptionId")).isFalse();
        assertThat(json.valueToTree(correct).has("interruptionId")).isFalse();
    }
}
