package com.metricplatform.runtimeimpl.agent;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;

import static org.assertj.core.api.Assertions.assertThat;

class OverAllStateTest {
    @Test
    void updatesIdentifiedMessagesInPlaceAndKeepsAnonymousMessagesInOrder() {
        var first = new UserMessage("问题");
        var original = AssistantMessage.builder().content("草稿").properties(Map.of("messageId", "answer")).build();
        var revised = AssistantMessage.builder().content("定稿").properties(Map.of("messageId", "answer")).build();
        var followUp = new UserMessage("继续");
        var state = new OverAllState(List.of(first, original, followUp));

        state.updateState(Map.of(AgentHook.MESSAGES, revised, "round", 1));
        state.updateState(Map.of(AgentHook.MESSAGES, List.of(followUp), "round", 2));
        assertThat(state.messages()).containsExactly(first, revised, followUp, followUp);
        assertThat(state.value("round", Integer.class)).contains(2);

        state.updateState(Map.of(AgentHook.MESSAGES, new OverAllState.ReplaceAllWith(List.of())));
        assertThat(state.messages()).isEmpty();
        assertThat(state.value("round", Integer.class)).contains(2);
    }
}
