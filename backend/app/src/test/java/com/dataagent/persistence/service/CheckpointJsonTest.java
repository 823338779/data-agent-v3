package com.dataagent.persistence.service;

import java.math.BigInteger;
import java.net.URI;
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
import org.springframework.ai.chat.messages.part.OpaquePayload;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolCallPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.messages.part.UnknownPart;
import org.springframework.ai.content.Media;

import static org.assertj.core.api.Assertions.assertThat;

class CheckpointJsonTest {
    @Test
    void restoresMessagesWithToolPairsReasoningAndMedia() {
        OpaquePayload payload = new OpaquePayload("provider", "reasoning", "opaque");
        AssistantMessage.ToolCall call = new AssistantMessage.ToolCall("call-1", "function", "lookup", "{\"page\":1}");
        MediaPart binary = MediaPart.of(Media.builder().mimeType(Media.Format.IMAGE_PNG)
                .data(new byte[]{1, 2, 3}).name("image.png").build());
        URI uri = URI.create("https://example.com/attachment.png");
        MediaPart remote = MediaPart.of(Media.builder().mimeType(Media.Format.IMAGE_PNG).data(uri).build());
        ReasoningPart reasoning = new ReasoningPart("推理片段", "摘要", payload, Map.of("index", "0"));
        UnknownPart unknown = new UnknownPart("provider", "custom", "{\"custom\":true}", payload, Map.of());
        AssistantMessage assistant = AssistantMessage.builder()
                .parts(List.of(reasoning, TextPart.of("已查询"), ToolCallPart.of(call), unknown))
                .properties(Map.of("runtime.allowedToolNames", List.of("ask_user", "lookup"))).build();
        ToolResultPart receipt = new ToolResultPart(call.id(), call.name(),
                List.of(TextPart.of("无结果"), binary), true, null, Map.of("trace", "receipt"));
        List<Message> messages = List.of(new SystemMessage("规则"),
                UserMessage.builder().text("查询").parts(List.of(remote)).build(), assistant,
                ToolResponseMessage.builder().result(receipt).build());

        List<Message> restored = CheckpointJson.readMessages(CheckpointJson.write(
                messages.stream().map(CheckpointJson::encodeMessage).toList()));
        assertThat(restored.get(0)).isEqualTo(messages.get(0));
        assertThat(((UserMessage) restored.get(1)).getMedia().get(0).getData()).isEqualTo(uri.toString());
        assertThat(((AssistantMessage) restored.get(2)).getParts()).containsExactlyElementsOf(assistant.getParts());
        assertThat(restored.get(2).getMetadata()).containsEntry("runtime.allowedToolNames", List.of("ask_user", "lookup"));
        ToolResultPart saved = ((ToolResponseMessage) restored.get(3)).getResults().get(0);
        assertThat(saved.id()).isEqualTo(call.id());
        assertThat(saved.isError()).isTrue();
        assertThat(saved.attributes()).containsEntry("trace", "receipt");
        assertThat(((MediaPart) saved.content().get(1)).media().getDataAsByteArray()).containsExactly(1, 2, 3);
    }

    @Test
    void preservesNullsDecimalsLargeIntegersAndLiteralBusinessKeys() {
        Map<String, Object> business = new LinkedHashMap<>();
        business.put("nullable", null);
        business.put("types", List.of(1, 10_000_000d, new BigInteger("9223372036854775808")));
        business.put("literal", Map.of("$ref", "$.types"));
        Map<String, Object> restored = CheckpointJson.readObject(CheckpointJson.write(business));
        assertThat(restored).containsEntry("nullable", null).containsEntry("literal", Map.of("$ref", "$.types"));
        assertThat(restored.get("types")).isEqualTo(business.get("types"));
    }
}
