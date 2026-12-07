package com.dataagent.runtime.interceptor;

import com.dataagent.runtime.toolexecutor.ToolCallRequest;
import com.dataagent.runtime.toolexecutor.ToolCallResponse;

/** 执行拦截器链中的下一次工具调用。 */
@FunctionalInterface
public interface ToolCallHandler {
    ToolCallResponse call(ToolCallRequest request);
}
