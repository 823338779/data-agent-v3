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
        Media media = Media.builder().mimeType(Media.Format.IMAGE_PNG).id("image").name("image.png")
                .data(bytes).build();
        MediaPart part = MediaPart.of(media).withAttributes(Map.of("source", "tool"));
        UserMessage question = UserMessage.builder().text("看图").parts(List.of(part)).build();
        ToolResultPart result = new ToolResultPart("call", "lookup", List.of(part),
                true, null, Map.of("source", "lookup"));
        ToolResponseMessage tool = ToolResponseMessage.builder().result(result).build();
        OverAllState state = new OverAllState(Map.of("messages", List.of(question, tool)));
        Map<String, Object> snapshot = state.data();
        OverAllState restored = new OverAllState(snapshot);

        bytes[0] = 9;
        ((UserMessage) state.messages().get(0)).getMedia().get(0).getDataAsByteArray()[1] = 8;
        ToolResponseMessage restoredTool = (ToolResponseMessage) restored.messages().get(1);
        ((MediaPart) restoredTool.getResults().get(0).content().get(0)).media().getDataAsByteArray()[2] = 7;

        List<Message> savedMessages = (List<Message>) snapshot.get("messages");
        Media savedMedia = ((UserMessage) savedMessages.get(0)).getMedia().get(0);
        assertThat(savedMedia.getDataAsByteArray()).containsExactly(1, 2, 3);
        assertThat(savedMedia.getId()).isEqualTo("image");
        assertThat(savedMedia.getName()).isEqualTo("image.png");
        ToolResultPart savedResult = ((ToolResponseMessage) savedMessages.get(1)).getResults().get(0);
        assertThat(savedResult.isError()).isTrue();
        assertThat(savedResult.attributes()).containsEntry("source", "lookup");
        MediaPart savedPart = (MediaPart) savedResult.content().get(0);
        assertThat(savedPart.media().getDataAsByteArray()).containsExactly(1, 2, 3);
        assertThat(savedPart.attributes()).containsEntry("source", "tool");
    }

    @Test
    void copiesEveryMessageRoleWithNullableMetadata() {
        LinkedHashMap<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("optional", null);
        metadata.put("details", new LinkedHashMap<>(Map.of("source", "initial")));
        List<Message> source = List.of(UserMessage.builder().text("问题").metadata(metadata).build(),
                SystemMessage.builder().text("指令").metadata(metadata).build(),
                AssistantMessage.builder().content("回答").properties(metadata).build(),
                ToolResponseMessage.builder().metadata(metadata).build());
        OverAllState restored = new OverAllState(Map.of("messages", source));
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
        UserMessage question = new UserMessage("问题");
        AssistantMessage answer = new AssistantMessage("回答");
        OverAllState state = new OverAllState(Map.of("messages", List.of(question, answer), "checkedRound", 2,
                "order", Map.of("status", "shipped")));

        assertThat(state.messages()).containsExactly(question, answer);
        assertThat(state.value("checkedRound", Integer.class)).contains(2);
        assertThat(state.data()).containsEntry("checkedRound", 2).containsEntry("order", Map.of("status", "shipped"));
        assertThat(new OverAllState(Map.of()).messages()).isEmpty();
    }

    @Test
    @SuppressWarnings("unchecked")
    void detachesNestedStateAndMessageMetadata() {
        ArrayList<String> items = new ArrayList<>(Arrays.asList("first", null));
        LinkedHashMap<String, Object> details = new LinkedHashMap<>();
        details.put("items", items);
        LinkedHashMap<String, Object> messageDetails = new LinkedHashMap<>(Map.of("source", "initial"));
        UserMessage question = UserMessage.builder().text("问题").metadata(Map.of("details", messageDetails)).build();
        LinkedHashMap<String, Object> source = new LinkedHashMap<>();
        source.put("messages", List.of(question));
        source.put("details", details);
        source.put("optional", null);
        OverAllState state = new OverAllState(source);
        Map<String, Object> snapshot = state.data();

        items.add("changed");
        messageDetails.put("source", "changed");
        ((Map<String, Object>) state.value("details", Map.class).orElseThrow()).put("extra", true);
        OverAllState restored = new OverAllState(snapshot);
        restored.updateState(Map.of("messages", new UserMessage("继续")));
        ((Map<String, Object>) restored.messages().get(0).getMetadata().get("details")).put("source", "restored");

        assertThat(snapshot).containsEntry("optional", null)
                .containsEntry("details", Map.of("items", Arrays.asList("first", null)));
        List<Message> savedMessages = (List<Message>) snapshot.get("messages");
        assertThat(savedMessages).hasSize(1);
        assertThat(savedMessages.get(0).getMetadata()).containsEntry("details", Map.of("source", "initial"));
        assertThat(state.messages().get(0).getMetadata()).containsEntry("details", Map.of("source", "initial"));
    }

    @Test
    void appendsMessagesAndReplacesTheWholeList() {
        UserMessage first = new UserMessage("问题");
        AssistantMessage original = AssistantMessage.builder().content("草稿")
                .properties(Map.of("messageId", "answer")).build();
        AssistantMessage revised = AssistantMessage.builder().content("定稿")
                .properties(Map.of("messageId", "answer")).build();
        UserMessage followUp = new UserMessage("继续");
        OverAllState state = new OverAllState(List.of(first, original, followUp));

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
