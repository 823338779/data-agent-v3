package com.dataagent.runtime.interceptor;

import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.tool.ToolExecutionResult;
import java.util.function.Function;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.model.ToolContext;

/** 环绕单次工具调用（含提问和工作流）。可改写参数、重试、直接返回结果或产出批次中止信号。 */
@FunctionalInterface
public interface ToolInterceptor {
    ToolExecutionResult interceptToolCall(AgentLoopState state, ToolCall call, ToolContext toolContext,
            Function<ToolCall, ToolExecutionResult> next);
}
