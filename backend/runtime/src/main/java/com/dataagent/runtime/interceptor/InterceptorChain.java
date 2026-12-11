package com.dataagent.runtime.interceptor;

import java.util.List;

import com.dataagent.runtime.agent.ModelCallHandler;

/** 模型和工具调用按注册顺序由外到内包裹。 */
public final class InterceptorChain {
    /** 工具类不允许实例化。 */
    private InterceptorChain() {}

    /** 将模型拦截器列表按洋葱模型由外向内串联，最先注册的拦截器最先收到请求、最后收到响应。 */
    public static ModelCallHandler chainModelInterceptors(List<ModelInterceptor> interceptors,
                                                          ModelCallHandler baseHandler) {
        // 从最内层的真实模型调用处理器开始逐层向外包裹。
        ModelCallHandler current = baseHandler;
        // 逆序遍历列表，确保索引 0 的拦截器位于最外层。
        for (int i = interceptors.size() - 1; i >= 0; i--) {
            ModelInterceptor interceptor = interceptors.get(i);
            ModelCallHandler next = current;
            current = request -> interceptor.interceptModel(request, next);
        }
        return current;
    }

    /** 将工具拦截器列表按洋葱模型由外向内串联，最先注册的拦截器最先拦截调用。 */
    public static ToolCallHandler chainToolInterceptors(List<ToolInterceptor> interceptors,
                                                        ToolCallHandler baseHandler) {
        // 从最内层的真实工具执行处理器开始逐层向外包裹。
        ToolCallHandler current = baseHandler;
        // 逆序遍历列表，确保索引 0 的拦截器位于最外层。
        for (int i = interceptors.size() - 1; i >= 0; i--) {
            ToolInterceptor interceptor = interceptors.get(i);
            ToolCallHandler next = current;
            current = invocation -> interceptor.interceptToolCall(invocation, next);
        }
        return current;
    }
}
