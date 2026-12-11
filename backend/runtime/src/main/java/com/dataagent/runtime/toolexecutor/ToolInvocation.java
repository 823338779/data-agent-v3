package com.dataagent.runtime.toolexecutor;

import com.dataagent.model.agent.AgentRunContext;
import com.dataagent.runtime.agent.AgentState;
import org.springframework.ai.chat.messages.AssistantMessage;

/** 单次工具调用的扁平上下文，供工具拦截器和生命周期监听器共享。 */
public record ToolInvocation(
        AssistantMessage.ToolCall toolCall,
        AgentRunContext runContext,
        AgentState agentState) {

    /** 返回仅替换入参 JSON 的新调用上下文，保留原调用 ID、类型、工具名与运行状态。 */
    public ToolInvocation withArguments(String argumentsJson) {
        return new ToolInvocation(
                new AssistantMessage.ToolCall(toolCall.id(), toolCall.type(), toolCall.name(), argumentsJson),
                runContext,
                agentState);
    }
}
