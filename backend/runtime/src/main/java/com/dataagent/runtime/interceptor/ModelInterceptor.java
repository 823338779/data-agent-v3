package com.dataagent.runtime.interceptor;

import com.dataagent.runtime.agent.ModelCallHandler;
import com.dataagent.runtime.agent.ModelRequest;
import org.springframework.ai.chat.model.ChatResponse;
import reactor.core.publisher.Flux;

/** 包裹模型调用，可改写请求、替换响应、短路或重试。 */
public interface ModelInterceptor extends Interceptor {
    Flux<ChatResponse> interceptModel(ModelRequest request, ModelCallHandler next);
}
