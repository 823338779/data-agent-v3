package com.datagent.persistence;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.assertThat;

class SessionMessageTest {
    @Test void replaysExistingPayloadsWithTheOriginalArgumentsIdsAndResultStatus() {
        String payloads = """
                [
                  {"role":"user","content":"question","calls":[],"toolCallId":null,"success":null},
                  {"role":"assistant","content":"checking","calls":[
                    {"id":"a","name":"first","arguments":"{  }"},
                    {"id":"b","name":"second","arguments":"{}"}
                  ],"toolCallId":null,"success":null},
                  {"role":"tool","content":"failed","calls":[],"toolCallId":"b","success":false},
                  {"role":"tool","content":"done","calls":[],"toolCallId":"a","success":true},
                  {"role":"assistant","content":"","calls":[{"id":"a","name":"third","arguments":"{}"}],"toolCallId":null,"success":null},
                  {"role":"tool","content":"again","calls":[],"toolCallId":"a","success":true}
                ]
                """;
        JsonMapper json = new JsonMapper();
        List<SessionMessage> rows = json.readValue(payloads, new TypeReference<>() {});
        assertThat(json.readTree(json.writeValueAsString(rows))).isEqualTo(json.readTree(payloads));

        List<Message> replay = SessionMessage.toSpring(rows);
        assertThat(replay).hasSize(rows.size());
        assertThat(replay.getFirst()).isInstanceOf(UserMessage.class);
        AssistantMessage assistant = (AssistantMessage) replay.get(1);
        assertThat(assistant.getToolCalls()).containsExactly(
                new AssistantMessage.ToolCall("a", "function", "first", "{  }"),
                new AssistantMessage.ToolCall("b", "function", "second", "{}"));
        assertThat(SessionMessage.assistant(assistant)).isEqualTo(rows.get(1));
        assertResult(replay.get(2), "b", "second", "failed", true);
        assertResult(replay.get(3), "a", "first", "done", false);
        assertResult(replay.get(5), "a", "third", "again", false);
    }

    private void assertResult(Message message, String id, String name, String text, boolean error) {
        var result = ((ToolResponseMessage) message).getResults().getFirst();
        assertThat(result.toToolResponse()).isEqualTo(new ToolResponseMessage.ToolResponse(id, name, text));
        assertThat(result.isError()).isEqualTo(error);
    }
}
