package com.dataagent.runtime.agent;

import org.springframework.ai.chat.model.ChatResponse;
import reactor.core.publisher.Flux;

/** 执行拦截器链中的下一次模型调用。 */
@FunctionalInterface
public interface ModelCallHandler {
    Flux<ChatResponse> call(ModelRequest request);
}
