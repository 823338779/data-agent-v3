package com.dataagent.runtime.agent.interceptor;

import com.dataagent.runtime.agent.ToolCallHandler;
import com.dataagent.runtime.agent.ToolCallRequest;
import com.dataagent.runtime.agent.ToolCallResponse;

/** 包裹单次工具调用，可改写参数、替换结果、短路或重试。 */
public abstract class ToolInterceptor implements Interceptor {
    public abstract ToolCallResponse interceptToolCall(ToolCallRequest request, ToolCallHandler handler);
}
