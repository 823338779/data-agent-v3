package com.metricplatform.runtimeimpl.workflow;

import org.springframework.ai.chat.messages.AssistantMessage;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

/** 工作流 Agent 的人工提问工具，工具结果由用户回复提供。 */
public final class AskUserTool implements ToolCallback {
    public static final String NAME = "ask_user";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final ToolDefinition definition;

    public AskUserTool() {
        this("向用户提出一个问题，等待回答后继续当前节点。");
    }

    public AskUserTool(String description) {
        definition = ToolDefinition.builder()
            .name(NAME)
            .description(description)
            .inputSchema("""
                    {"type":"object","properties":{"question":{"type":"string"},
                    "options":{"type":"array","items":{"type":"string"}},"confirmWorkflowStart":{"type":"boolean"}},"required":["question"]}
                    """)
            .build();
    }

    public static boolean confirmsWorkflowStart(AssistantMessage.ToolCall ask) {
        JsonNode confirm = JSON.readTree(ask.arguments()).path("confirmWorkflowStart");
        return confirm.isBoolean() && confirm.asBoolean();
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return definition;
    }

    @Override
    public String call(String arguments) {
        throw new IllegalStateException("ask_user 需要通过检查点接收用户回复");
    }
}
