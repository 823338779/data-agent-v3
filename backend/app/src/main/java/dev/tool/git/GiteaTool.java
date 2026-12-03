package dev.tool.git;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.util.JsonHelper;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator;

import java.util.LinkedHashMap;
import java.util.List;

/** Gitea 工具共享 JSON 输入与错误回执格式。 */
public abstract class GiteaTool implements ToolCallback {
    public static final String REPOSITORY_CONTEXT_KEY = GitRepository.class.getName();
    private static final JsonHelper OUTPUTS = new JsonHelper();
    private static final ObjectMapper INPUTS = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .withCoercionConfigDefaults(config -> {
                for (var shape : List.of(CoercionInputShape.Integer, CoercionInputShape.Float,
                        CoercionInputShape.String, CoercionInputShape.Boolean)) {
                    config.setCoercion(shape, CoercionAction.Fail);
                }
            }).build();
    private final ToolDefinition definition;

    GiteaTool(ToolDefinition definition) {
        this.definition = definition;
    }

    static ToolDefinition definition(String name, String description, Class<?> input) {
        return ToolDefinition.builder().name(name).description(description)
                .inputSchema(JsonSchemaGenerator.generateForType(input)).build();
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return definition;
    }

    @Override
    public String call(String input) {
        return error(missingToolContext(), null);
    }

    static GitRepository repository(ToolContext context) {
        if (context != null && context.getContext().get(REPOSITORY_CONTEXT_KEY) instanceof GitRepository repository) {
            return repository;
        }
        throw missingToolContext();
    }

    private static GitRepository.Failure missingToolContext() {
        return new GitRepository.Failure("MISSING_TOOL_CONTEXT", "请从聊天轮次调用该工具。");
    }

    <T> T parse(String json, Class<T> type) {
        try {
            T input = json == null ? null : INPUTS.readValue(json, type);
            if (input != null) return input;
        } catch (JsonProcessingException invalid) {
            // 输入错误回执不包含用户原文。
        }
        throw new GitRepository.Failure("INVALID_ARGUMENT", "请按 " + definition.name() + " 的参数定义提供 JSON 对象。");
    }

    static String error(GitRepository.Failure failure, GitRepository.Snapshot snapshot) {
        var result = new LinkedHashMap<String, Object>();
        result.put("code", failure.code);
        result.put("message", failure.getMessage());
        if (!failure.missingFields.isEmpty()) result.put("missingFields", failure.missingFields);
        if (snapshot != null) {
            result.put("repository", snapshot.target.repository());
            result.put("branch", snapshot.target.branch());
            result.put("commitSha", snapshot.sha);
        }
        return OUTPUTS.toJson(result);
    }

    public static boolean failed(String name, String result) {
        return switch (name) {
            case GitListTool.NAME, GitReadTool.NAME, GitSearchTool.NAME, GitBranchesTool.NAME ->
                    OUTPUTS.fromJsonToMap(result).containsKey("code");
            default -> false;
        };
    }
}
