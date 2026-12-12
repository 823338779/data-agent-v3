package com.dataagent.runtime.interceptor;

import com.dataagent.runtime.agent.ModelCallHandler;
import com.dataagent.runtime.agent.ModelRequest;
import org.springframework.ai.chat.model.ChatResponse;
import reactor.core.publisher.Flux;

/** 将单个模型拦截器与下一层处理器串联的调用处理器节点。 */
final class InterceptingModelCallHandler implements ModelCallHandler {

    private final ModelInterceptor interceptor;
    private final ModelCallHandler next;

    InterceptingModelCallHandler(ModelInterceptor interceptor, ModelCallHandler next) {
        this.interceptor = interceptor;
        this.next = next;
    }

    @Override
    public Flux<ChatResponse> call(ModelRequest request) {
        return interceptor.interceptModel(request, next);
    }
}
