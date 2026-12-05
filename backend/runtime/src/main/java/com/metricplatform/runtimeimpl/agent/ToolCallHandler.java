package com.metricplatform.runtimeimpl.agent;

/** 执行拦截器链中的下一次工具调用。 */
@FunctionalInterface
public interface ToolCallHandler {
    ToolCallResponse call(ToolCallRequest request);
}
