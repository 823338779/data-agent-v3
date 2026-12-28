package com.dataagent.app.workflow;

import com.dataagent.model.tool.AgentTool;
import com.dataagent.model.tool.ToolExecutionResult;
import com.dataagent.model.tool.ToolReceiptResult;
import com.dataagent.runtime.helper.ConversationTranscript;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.ToolDefinition;

final class StubAgentTool implements AgentTool {
    private final ToolDefinition definition;

    StubAgentTool(String name) {
        this.definition = ToolDefinition.builder()
                .name(name)
                .description("测试桩工具：" + name)
                .inputSchema("{\"type\":\"object\"}")
                .build();
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return definition;
    }

    @Override
    public String call(String toolInput) {
        return "ok";
    }

    @Override
    public ToolExecutionResult invoke(ToolCall call, ToolContext context) {
        return new ToolReceiptResult(ConversationTranscript.toolResult(call, "ok"));
    }
}
