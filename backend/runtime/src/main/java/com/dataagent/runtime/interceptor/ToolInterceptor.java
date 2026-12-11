package com.dataagent.runtime.interceptor;

import com.dataagent.runtime.toolexecutor.ToolInvocation;
import org.springframework.ai.chat.messages.part.ToolResultPart;

/** 包裹单次工具调用，可改写参数、替换结果、短路或重试。 */
public interface ToolInterceptor extends Interceptor {
    /** 拦截单次工具调用，可通过 next.call(...) 放行或直接返回自定义工具回执。 */
    ToolResultPart interceptToolCall(ToolInvocation invocation, ToolCallHandler next);
}
