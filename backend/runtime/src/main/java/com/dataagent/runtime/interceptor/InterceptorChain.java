package com.dataagent.runtime.interceptor;

import java.util.List;

import com.dataagent.runtime.agent.*;
import com.dataagent.runtime.toolexecutor.ToolCallRequest;
import com.dataagent.runtime.toolexecutor.ToolCallResponse;

/** 模型和工具调用按注册顺序由外到内包裹。 */
public final class InterceptorChain {
    private InterceptorChain() {}

    public static ModelCallHandler chainModelInterceptors(List<ModelInterceptor> interceptors,
                                                          ModelCallHandler baseHandler) {
        ModelCallHandler current = baseHandler;
        for (int i = interceptors.size() - 1; i >= 0; i--) {
            ModelInterceptor interceptor = interceptors.get(i);
            ModelCallHandler next = current;
            current = new ModelCallHandler() {
                @Override
                public ModelResponse call(ModelRequest request) {
                    return interceptor.interceptModel(request, next);
                }
            };
        }
        return current;
    }

    public static ToolCallHandler chainToolInterceptors(List<ToolInterceptor> interceptors,
                                                        ToolCallHandler baseHandler) {
        ToolCallHandler current = baseHandler;
        for (int i = interceptors.size() - 1; i >= 0; i--) {
            ToolInterceptor interceptor = interceptors.get(i);
            ToolCallHandler next = current;
            current = new ToolCallHandler() {
                @Override
                public ToolCallResponse call(ToolCallRequest request) {
                    return interceptor.interceptToolCall(request, next);
                }
            };
        }
        return current;
    }
}
