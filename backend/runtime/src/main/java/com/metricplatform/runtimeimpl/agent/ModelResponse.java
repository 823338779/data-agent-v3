package com.metricplatform.runtimeimpl.agent;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import reactor.core.publisher.Flux;

/** 模型响应：普通调用携带助手消息，流式调用携带响应流。 */
public class ModelResponse {
    private final Object message;
    private final ChatResponse chatResponse;

    public ModelResponse(Object message) {
        this(message, null);
    }

    public ModelResponse(Object message, ChatResponse chatResponse) {
        this.message = message;
        this.chatResponse = chatResponse;
    }

    public static ModelResponse of(AssistantMessage message) {
        return new ModelResponse(message);
    }

    public static ModelResponse of(AssistantMessage message, ChatResponse chatResponse) {
        return new ModelResponse(message, chatResponse);
    }

    public static ModelResponse of(Flux<ChatResponse> flux) {
        return new ModelResponse(flux);
    }

    public Object getMessage() {
        return message;
    }

    /** 原始调用响应；短路响应和流式调用可为空。 */
    public ChatResponse getChatResponse() {
        return chatResponse;
    }
}
