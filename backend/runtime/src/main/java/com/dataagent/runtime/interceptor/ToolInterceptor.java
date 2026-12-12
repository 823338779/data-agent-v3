package com.dataagent.runtime.interceptor;

import com.dataagent.model.agent.AgentRunContext;
import com.dataagent.model.tool.ToolExecutionResult;
import java.util.function.Function;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;

/** 环绕单次工具调用（含提问和工作流）。可改写参数、重试或直接返回结果。 */
@FunctionalInterface
public interface ToolInterceptor {
    ToolExecutionResult interceptToolCall(AgentRunContext context, ToolCall call, Function<ToolCall, ToolExecutionResult> next);
}
