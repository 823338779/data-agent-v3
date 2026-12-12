package com.dataagent.runtime.interceptor;

import com.dataagent.model.tool.ToolExecutionResult;
import com.dataagent.model.tool.ToolInvocation;

/** 执行拦截器链中的下一次工具调用。 */
@FunctionalInterface
public interface ToolCallHandler {
    /** 接收单次工具调用上下文并返回统一工具执行结果。 */
    ToolExecutionResult call(ToolInvocation invocation);
}
