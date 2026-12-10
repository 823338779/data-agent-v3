package com.dataagent.tool.chat;

import java.util.ArrayList;
import java.util.List;

import com.dataagent.model.chat.PendingQuestion;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 聊天中的提问工具，工具结果由用户回复提供。 */
public final class AskUserTool implements ToolCallback {
    public static final String NAME = "ask_user";
    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();
    private final ToolDefinition definition;

    public AskUserTool() {
        this("向用户提出问题，等待回答后继续聊天。");
    }

    public AskUserTool(String description) {
        definition = ToolDefinition.builder()
            .name(NAME)
            .description(description)
            .inputSchema("""
                    {"type":"object","properties":{"question":{"type":"string"},
                    "options":{"type":"array","items":{"type":"string"}}},"required":["question"]}
                    """)
            .build();
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return definition;
    }

    @Override
    public String call(String argumentsJson) {
        throw new UnsupportedOperationException("ask_user 由 ToolBatchExecutor 直接处理");
    }

    /** 解析并校验提问参数，供 ToolBatchExecutor 构造待答问题。 */
    public PendingQuestion parseQuestion(String toolCallId, String argumentsJson) {
        JsonNode arguments;
        try {
            arguments = JSON_MAPPER.readTree(argumentsJson);
        } catch (JacksonException failure) {
            throw new IllegalArgumentException("提问参数格式无效", failure);
        }
        JsonNode question = arguments.path("question");
        if (!question.isString() || question.asString().isBlank()) {
            throw new IllegalArgumentException("提问不能为空");
        }
        List<String> options = new ArrayList<>();
        if (arguments.has("options")) {
            JsonNode choices = arguments.get("options");
            if (!choices.isArray()) {
                throw new IllegalArgumentException("选项必须是字符串数组");
            }
            for (JsonNode choice : choices) {
                if (!choice.isString()) {
                    throw new IllegalArgumentException("选项必须是字符串");
                }
                options.add(choice.asString());
            }
        }
        return new PendingQuestion(toolCallId, question.asString().trim(), options);
    }
}
