package com.dataagent.runtime.interceptor;

import java.util.List;

import com.dataagent.runtime.agent.ModelCallHandler;

/** 模型和工具调用按注册顺序由外到内包裹。 */
public final class InterceptorChain {
    private InterceptorChain() {}

    public static ModelCallHandler chainModelInterceptors(List<ModelInterceptor> interceptors,
                                                          ModelCallHandler baseHandler) {
        ModelCallHandler current = baseHandler;
        for (int i = interceptors.size() - 1; i >= 0; i--) {
            ModelInterceptor interceptor = interceptors.get(i);
            ModelCallHandler next = current;
            current = request -> interceptor.interceptModel(request, next);
        }
        return current;
    }

    public static ToolCallHandler chainToolInterceptors(List<ToolInterceptor> interceptors,
                                                        ToolCallHandler baseHandler) {
        ToolCallHandler current = baseHandler;
        for (int i = interceptors.size() - 1; i >= 0; i--) {
            ToolInterceptor interceptor = interceptors.get(i);
            ToolCallHandler next = current;
            current = invocation -> interceptor.interceptToolCall(invocation, next);
        }
        return current;
    }
}
