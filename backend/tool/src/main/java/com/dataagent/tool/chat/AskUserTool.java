package com.dataagent.tool.chat;

import java.util.ArrayList;
import java.util.List;

import com.dataagent.model.chat.AskUserArguments;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.tool.AwaitUserInputResult;
import com.dataagent.tool.AbstractTool;
import lombok.Getter;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 聊天中的提问工具，工具结果由用户回复提供。 */
@Component
public final class AskUserTool extends AbstractTool<AskUserArguments, AwaitUserInputResult> {
    public static final String NAME = "ask_user";
    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();
    @Getter
    private final ToolDefinition toolDefinition;

    public AskUserTool() {
        toolDefinition = ToolDefinition.builder()
            .name(NAME)
            .description("向用户提问。用户可以自由回答或追问。收到追问时先解答，需要确认时再提问。")
            .inputSchema(JsonSchemaGenerator.generateForType(AskUserArguments.class))
            .build();
    }

    @Override
    protected AskUserArguments parse(String input) {
        JsonNode arguments;
        try {
            arguments = JSON_MAPPER.readTree(input);
        } catch (JacksonException failure) {
            throw new IllegalArgumentException("提问参数格式无效", failure);
        }
        JsonNode question = arguments.path("question");
        if (!question.isString()) {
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
        return new AskUserArguments(question.asString(), options);
    }

    @Override
    public AwaitUserInputResult execute(AskUserArguments input, ToolContext context) {
        if (input.question() == null || input.question().isBlank()) {
            throw new IllegalArgumentException("提问不能为空");
        }
        List<String> options = input.options() == null ? List.of() : input.options();
        return new AwaitUserInputResult(new PendingQuestion(toolCallId(context), input.question().trim(), options));
    }
}
