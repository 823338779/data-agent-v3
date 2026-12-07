package com.dataagent.runtime.interceptor;

import com.dataagent.runtime.toolexecutor.ToolCallRequest;
import com.dataagent.runtime.toolexecutor.ToolCallResponse;

/** 包裹单次工具调用，可改写参数、替换结果、短路或重试。 */
public abstract class ToolInterceptor implements Interceptor {
    public abstract ToolCallResponse interceptToolCall(ToolCallRequest request, ToolCallHandler handler);
}
