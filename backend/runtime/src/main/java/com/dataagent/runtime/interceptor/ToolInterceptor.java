package com.dataagent.runtime.interceptor;

import com.dataagent.model.tool.ToolExecutionResult;
import com.dataagent.model.tool.ToolInvocation;

/** 包裹单次工具调用，可改写参数、替换结果、短路或重试。 */
public interface ToolInterceptor extends Interceptor {
    /** 拦截单次工具调用，可通过 next.call(...) 放行或直接返回自定义工具执行结果。 */
    ToolExecutionResult interceptToolCall(ToolInvocation invocation, ToolCallHandler next);
}
