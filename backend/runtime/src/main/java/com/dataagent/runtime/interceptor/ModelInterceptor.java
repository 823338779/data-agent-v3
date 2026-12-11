package com.dataagent.runtime.interceptor;

import com.dataagent.runtime.agent.ModelCallHandler;
import com.dataagent.runtime.agent.ModelRequest;
import org.springframework.ai.chat.model.ChatResponse;
import reactor.core.publisher.Flux;

/** 包裹模型调用，可改写请求、替换响应、短路或重试。 */
public interface ModelInterceptor extends Interceptor {
    /** 拦截单次模型请求，可通过调用 next.call(...) 放行或直接返回自定义流式响应。 */
    Flux<ChatResponse> interceptModel(ModelRequest request, ModelCallHandler next);
}
