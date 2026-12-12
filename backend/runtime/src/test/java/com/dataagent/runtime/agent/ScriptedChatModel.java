package com.dataagent.runtime.agent;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import reactor.core.publisher.Flux;

final class ScriptedChatModel implements ChatModel {
    final List<Prompt> requests = new ArrayList<>();
    final Queue<Flux<ChatResponse>> replies = new ArrayDeque<>();

    @Override
    public ToolCallingChatOptions getOptions() {
        return ToolCallingChatOptions.builder().build();
    }

    void reply(AssistantMessage message) {
        replies.add(Flux.just(new ChatResponse(List.of(new Generation(message)))));
    }

    @Override
    public Flux<ChatResponse> stream(Prompt prompt) {
        requests.add(prompt);
        return replies.remove();
    }

    @Override
    public ChatResponse call(Prompt prompt) {
        throw new AssertionError("意外的同步调用");
    }
}
