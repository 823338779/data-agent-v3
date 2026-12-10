package com.dataagent.runtime.interceptor;

import com.dataagent.runtime.toolexecutor.ToolInvocation;
import org.springframework.ai.chat.messages.part.ToolResultPart;

/** 执行拦截器链中的下一次工具调用。 */
@FunctionalInterface
public interface ToolCallHandler {
    ToolResultPart call(ToolInvocation invocation);
}
