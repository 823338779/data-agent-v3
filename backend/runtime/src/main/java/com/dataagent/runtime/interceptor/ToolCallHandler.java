package com.dataagent.runtime.interceptor;

import com.dataagent.runtime.toolexecutor.ToolInvocation;
import org.springframework.ai.chat.messages.part.ToolResultPart;

/** 执行拦截器链中的下一次工具调用。 */
@FunctionalInterface
public interface ToolCallHandler {
    /** 接收单次工具调用上下文并返回工具执行回执。 */
    ToolResultPart call(ToolInvocation invocation);
}
