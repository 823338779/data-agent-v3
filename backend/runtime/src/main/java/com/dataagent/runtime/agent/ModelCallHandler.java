package com.dataagent.runtime.agent;

import org.springframework.ai.chat.model.ChatResponse;
import reactor.core.publisher.Flux;

/** 执行拦截器链中的下一次模型调用。 */
@FunctionalInterface
public interface ModelCallHandler {
    /** 接收经过当前拦截器处理后的模型请求，返回底层模型产生的流式响应。 */
    Flux<ChatResponse> call(ModelRequest request);
}
