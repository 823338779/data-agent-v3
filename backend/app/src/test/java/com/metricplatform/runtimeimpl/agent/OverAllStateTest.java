package com.metricplatform.runtimeimpl.agent;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;

import static org.assertj.core.api.Assertions.assertThat;

class OverAllStateTest {
    @Test
    void restoresAndExportsCompleteState() {
        var question = new UserMessage("问题");
        var answer = new AssistantMessage("回答");
        var state = new OverAllState(Map.of("messages", List.of(question, answer), "checkedRound", 2,
                "order", Map.of("status", "shipped")));

        assertThat(state.messages()).containsExactly(question, answer);
        assertThat(state.value("checkedRound", Integer.class)).contains(2);
        assertThat(state.data()).containsEntry("checkedRound", 2).containsEntry("order", Map.of("status", "shipped"));
        assertThat(new OverAllState(Map.of()).messages()).isEmpty();
    }

    @Test
    @SuppressWarnings("unchecked")
    void detachesNestedStateAndMessageMetadata() {
        var items = new ArrayList<>(Arrays.asList("first", null));
        var details = new LinkedHashMap<String, Object>();
        details.put("items", items);
        var messageDetails = new LinkedHashMap<String, Object>(Map.of("source", "initial"));
        var question = UserMessage.builder().text("问题").metadata(Map.of("details", messageDetails)).build();
        var source = new LinkedHashMap<String, Object>();
        source.put("messages", List.of(question));
        source.put("details", details);
        source.put("optional", null);
        var state = new OverAllState(source);
        var snapshot = state.data();

        items.add("changed");
        messageDetails.put("source", "changed");
        ((Map<String, Object>) state.value("details", Map.class).orElseThrow()).put("extra", true);
        var restored = new OverAllState(snapshot);
        restored.updateState(Map.of("messages", new UserMessage("继续")));
        ((Map<String, Object>) restored.messages().get(0).getMetadata().get("details")).put("source", "restored");

        assertThat(snapshot).containsEntry("optional", null)
                .containsEntry("details", Map.of("items", Arrays.asList("first", null)));
        var savedMessages = (List<org.springframework.ai.chat.messages.Message>) snapshot.get("messages");
        assertThat(savedMessages).hasSize(1);
        assertThat(savedMessages.get(0).getMetadata()).containsEntry("details", Map.of("source", "initial"));
        assertThat(state.messages().get(0).getMetadata()).containsEntry("details", Map.of("source", "initial"));
    }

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
