package com.dataagent.runtime.agent;

import org.springframework.ai.chat.model.ChatResponse;
import reactor.core.publisher.Flux;

/** 测试用模型调用处理器：记录收到的请求并返回预设响应。 */
public final class CapturingModelCallHandler implements ModelCallHandler {

    private final ChatResponse response;
    private ModelRequest capturedRequest;

    public CapturingModelCallHandler() {
        this.response = null;
    }

    public CapturingModelCallHandler(ChatResponse response) {
        this.response = response;
    }

    @Override
    public Flux<ChatResponse> call(ModelRequest request) {
        this.capturedRequest = request;
        return response == null ? Flux.empty() : Flux.just(response);
    }

    public ModelRequest capturedRequest() {
        return capturedRequest;
    }
}
