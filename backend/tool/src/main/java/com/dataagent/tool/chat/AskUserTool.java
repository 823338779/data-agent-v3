package com.dataagent.tool.chat;

import java.util.ArrayList;
import java.util.List;

import com.dataagent.model.chat.AskUserArguments;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.tool.AwaitUserInputResult;
import com.dataagent.model.tool.BatchControlTool;
import com.dataagent.model.tool.ToolExecutionResult;
import com.dataagent.model.tool.ToolInvocation;
import lombok.Getter;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 聊天中的提问工具，工具结果由用户回复提供。 */
@Component
public final class AskUserTool implements BatchControlTool {
    public static final String NAME = "ask_user";
    private static final String INPUT_SCHEMA = JsonSchemaGenerator.generateForType(AskUserArguments.class);
    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();
    @Getter
    private final ToolDefinition toolDefinition;

    @Autowired
    public AskUserTool() {
        this("向用户提出问题，等待回答后继续聊天。");
    }

    public AskUserTool(String description) {
        toolDefinition = ToolDefinition.builder()
            .name(NAME)
            .description(description)
            .inputSchema(INPUT_SCHEMA)
            .build();
    }

    @Override
    public ToolExecutionResult execute(ToolInvocation invocation) {
        PendingQuestion question = parseQuestion(invocation.toolCall().id(), invocation.toolCall().arguments());
        return new AwaitUserInputResult(question);
    }

    /** 解析并校验提问参数，构造待答问题。 */
    private PendingQuestion parseQuestion(String toolCallId, String argumentsJson) {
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
