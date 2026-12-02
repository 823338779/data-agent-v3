package com.datagent.support;

import java.util.List;
import java.util.function.Function;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.part.StreamingParts;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import reactor.core.publisher.Flux;

import static org.mockito.Mockito.*;

public final class ChatModelFixture {
    private ChatModelFixture() {}

    public static ChatModel streaming(Function<Prompt, Flux<ChatResponse>> respond) {
        ChatModel model = mock(ChatModel.class);
        stubModelOptions(model);
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> respond.apply(invocation.getArgument(0)));
        return model;
    }

    public static void stubModelOptions(ChatModel model) {
        when(model.getOptions()).thenReturn(ToolCallingChatOptions.builder().build());
    }

    public static Flux<ChatResponse> reply(String text) {
        return Flux.just(response(new AssistantMessage(text)));
    }

    public static Flux<ChatResponse> toolReply(String text, AssistantMessage.ToolCall... calls) {
        return Flux.just(response(AssistantMessage.builder().content(text).toolCalls(List.of(calls)).build()));
    }

    public static AssistantMessage.ToolCall toolCall(String id, String name, String arguments) {
        return new AssistantMessage.ToolCall(id, "function", name, arguments);
    }

    public static ChatResponse delta(String text) {
        return response(AssistantMessage.builder().part(StreamingParts.partial(TextPart.of(text), 0)).build());
    }

    public static ChatResponse response(AssistantMessage message) {
        return new ChatResponse(List.of(new Generation(message)));
    }

    public static List<ToolDefinition> definitions(Prompt prompt) {
        if (!(prompt.getOptions() instanceof ToolCallingChatOptions options) || options.getToolCallbacks() == null) return List.of();
        return options.getToolCallbacks().stream().map(ToolCallback::getToolDefinition).toList();
    }

    public static List<ToolResultPart> results(Prompt prompt) {
        return prompt.getInstructions().stream().filter(ToolResponseMessage.class::isInstance)
                .map(ToolResponseMessage.class::cast).flatMap(message -> message.getResults().stream()).toList();
    }

    public static ToolResultPart lastResult(Prompt prompt) {
        return ((ToolResponseMessage) prompt.getInstructions().getLast()).getResults().getLast();
    }

    public static String resultText(ToolResultPart result) {
        return result.toToolResponse().responseData();
    }
}
