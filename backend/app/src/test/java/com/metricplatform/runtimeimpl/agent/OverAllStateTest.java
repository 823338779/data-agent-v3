package com.metricplatform.runtimeimpl.agent;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.MediaPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.content.Media;

import static org.assertj.core.api.Assertions.assertThat;

class OverAllStateTest {
    @Test
    @SuppressWarnings("unchecked")
    void detachesBinaryMediaInMessagesAndNestedToolResults() {
        byte[] bytes = {1, 2, 3};
        var media = Media.builder().mimeType(Media.Format.IMAGE_PNG).id("image").name("image.png").data(bytes).build();
        var part = MediaPart.of(media).withAttributes(Map.of("source", "tool"));
        var question = UserMessage.builder().text("看图").parts(List.of(part)).build();
        var result = new ToolResultPart("call", "lookup", List.of(part), true, null, Map.of("source", "lookup"));
        var tool = ToolResponseMessage.builder().result(result).build();
        var state = new OverAllState(Map.of("messages", List.of(question, tool)));
        var snapshot = state.data();
        var restored = new OverAllState(snapshot);

        bytes[0] = 9;
        ((UserMessage) state.messages().get(0)).getMedia().get(0).getDataAsByteArray()[1] = 8;
        var restoredTool = (ToolResponseMessage) restored.messages().get(1);
        ((MediaPart) restoredTool.getResults().get(0).content().get(0)).media().getDataAsByteArray()[2] = 7;

        var savedMessages = (List<Message>) snapshot.get("messages");
        var savedMedia = ((UserMessage) savedMessages.get(0)).getMedia().get(0);
        assertThat(savedMedia.getDataAsByteArray()).containsExactly(1, 2, 3);
        assertThat(savedMedia.getId()).isEqualTo("image");
        assertThat(savedMedia.getName()).isEqualTo("image.png");
        var savedResult = ((ToolResponseMessage) savedMessages.get(1)).getResults().get(0);
        assertThat(savedResult.isError()).isTrue();
        assertThat(savedResult.attributes()).containsEntry("source", "lookup");
        var savedPart = (MediaPart) savedResult.content().get(0);
        assertThat(savedPart.media().getDataAsByteArray()).containsExactly(1, 2, 3);
        assertThat(savedPart.attributes()).containsEntry("source", "tool");
    }

    @Test
    void copiesEveryMessageRoleWithNullableMetadata() {
        var metadata = new LinkedHashMap<String, Object>();
        metadata.put("optional", null);
        metadata.put("details", new LinkedHashMap<>(Map.of("source", "initial")));
        var source = List.<Message>of(UserMessage.builder().text("问题").metadata(metadata).build(),
                SystemMessage.builder().text("指令").metadata(metadata).build(),
                AssistantMessage.builder().content("回答").properties(metadata).build(),
                ToolResponseMessage.builder().metadata(metadata).build());
        var restored = new OverAllState(Map.of("messages", source));
        assertThat(restored.messages()).containsExactlyElementsOf(source);
        for (int i = 0; i < source.size(); i++) {
            assertThat(restored.messages().get(i)).isNotSameAs(source.get(i));
            assertThat(restored.messages().get(i).getMetadata()).containsEntry("optional", null);
            assertThat(restored.messages().get(i).getMetadata().get("details"))
                    .isNotSameAs(source.get(i).getMetadata().get("details"));
        }
    }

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
        var savedMessages = (List<Message>) snapshot.get("messages");
        assertThat(savedMessages).hasSize(1);
        assertThat(savedMessages.get(0).getMetadata()).containsEntry("details", Map.of("source", "initial"));
        assertThat(state.messages().get(0).getMetadata()).containsEntry("details", Map.of("source", "initial"));
    }

    @Test
    void appendsMessagesAndReplacesTheWholeList() {
        var first = new UserMessage("问题");
        var original = AssistantMessage.builder().content("草稿").properties(Map.of("messageId", "answer")).build();
        var revised = AssistantMessage.builder().content("定稿").properties(Map.of("messageId", "answer")).build();
        var followUp = new UserMessage("继续");
        var state = new OverAllState(List.of(first, original, followUp));

        state.updateState(Map.of(AgentHook.MESSAGES, revised, "round", 1));
        state.updateState(Map.of(AgentHook.MESSAGES, List.of(followUp), "round", 2));
        assertThat(state.messages()).containsExactly(first, original, followUp, revised, followUp);
        assertThat(state.value("round", Integer.class)).contains(2);

        state.updateState(Map.of(AgentHook.MESSAGES, new OverAllState.ReplaceAllWith(List.of(revised, original, followUp))));
        assertThat(state.messages()).containsExactly(revised, original, followUp);

        state.updateState(Map.of(AgentHook.MESSAGES, new OverAllState.ReplaceAllWith(List.of())));
        assertThat(state.messages()).isEmpty();
        assertThat(state.value("round", Integer.class)).contains(2);
    }
}
