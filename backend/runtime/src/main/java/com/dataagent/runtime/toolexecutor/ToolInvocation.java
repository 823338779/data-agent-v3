package com.dataagent.runtime.toolexecutor;

import com.dataagent.model.agent.AgentRunContext;
import com.dataagent.runtime.agent.AgentState;
import org.springframework.ai.chat.messages.AssistantMessage;

/** 单次工具调用的扁平上下文，供工具拦截器和生命周期监听器共享。 */
public record ToolInvocation(
        AssistantMessage.ToolCall call,
        AgentRunContext context,
        AgentState state) {

    public ToolInvocation withArguments(String arguments) {
        return new ToolInvocation(
                new AssistantMessage.ToolCall(call.id(), call.type(), call.name(), arguments),
                context,
                state);
    }
}
