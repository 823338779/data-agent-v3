package com.dataagent.tool.git;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.execution.ToolExecutionException;
import org.springframework.ai.util.JsonHelper;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator;

import java.util.LinkedHashMap;
import java.util.List;

/** Gitea 工具共享 JSON 输入与错误回执格式。 */
public abstract class AbstractGiteaTool implements ToolCallback {
    static final JsonHelper JSON_HELPER = new JsonHelper();
    private static final ObjectMapper ARGUMENTS_MAPPER = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .withCoercionConfigDefaults(config -> {
                for (CoercionInputShape shape : List.of(CoercionInputShape.Integer, CoercionInputShape.Float,
                        CoercionInputShape.String, CoercionInputShape.Boolean)) {
                    config.setCoercion(shape, CoercionAction.Fail);
                }
            }).build();
    private final ToolDefinition definition;

    AbstractGiteaTool(ToolDefinition definition) {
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
        throw error(missingToolContext(), null);
    }

    private static GitRepository.GitRepositoryException missingToolContext() {
        return new GitRepository.GitRepositoryException("MISSING_TOOL_CONTEXT", "请从聊天轮次调用该工具。");
    }

    <T> T parse(String json, Class<T> type) {
        try {
            T input = json == null ? null : ARGUMENTS_MAPPER.readValue(json, type);
            if (input != null) return input;
        } catch (JsonProcessingException invalid) {
            // 输入错误回执不包含用户原文。
        }
        throw new GitRepository.GitRepositoryException("INVALID_ARGUMENT", "请按 " + definition.name() + " 的参数定义提供 JSON 对象。");
    }

    ToolExecutionException error(GitRepository.GitRepositoryException failure, GitRepository.RepositorySnapshot snapshot) {
        LinkedHashMap<String, Object> result = new LinkedHashMap<>();
        result.put("code", failure.code);
        result.put("message", failure.getMessage());
        if (!failure.missingFields.isEmpty()) result.put("missingFields", failure.missingFields);
        if (snapshot != null) {
            result.put("repository", snapshot.target.repositoryName());
            result.put("branch", snapshot.target.branchName());
            result.put("commitSha", snapshot.baseCommitSha);
        }
        return new ToolExecutionException(definition, new IllegalArgumentException(JSON_HELPER.toJson(result), failure));
    }
}
