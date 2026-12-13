package com.dataagent.model.tool;

import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;

/** Agent 通过 invoke 获取普通回执、待答请求或工作流接管结果。 */
public interface AgentTool extends ToolCallback {
    ToolExecutionResult invoke(ToolCall call, ToolContext context);
}
