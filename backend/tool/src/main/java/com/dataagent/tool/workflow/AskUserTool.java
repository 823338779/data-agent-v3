package com.dataagent.tool.workflow;

import org.springframework.ai.chat.messages.AssistantMessage;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import java.util.ArrayList;
import java.util.List;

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
        JsonNode args = JSON.readTree(arguments);
        JsonNode question = args.path("question");
        if (!question.isString() || question.asString().isBlank()) throw new IllegalArgumentException("提问不能为空");
        List<String> options = new ArrayList<>();
        if (args.has("options")) {
            JsonNode choices = args.get("options");
            if (!choices.isArray()) throw new IllegalArgumentException("选项必须是字符串数组");
            for (JsonNode choice : choices) {
                if (!choice.isString()) throw new IllegalArgumentException("选项必须是字符串");
                options.add(choice.asString());
            }
        }
        throw new UserInputRequired(question.asString().trim(), options);
    }
}
