package com.dataagent.tool.git;

import com.dataagent.model.git.GitRepositoryException;
import com.dataagent.model.git.GitToolError;
import com.dataagent.tool.AbstractTool;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.json.JsonMapper;
import lombok.Getter;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.execution.ToolExecutionException;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator;

import java.util.List;

/** Gitea 工具共享 JSON 输入与错误回执格式。 */
public abstract class AbstractGiteaTool<I, O> extends AbstractTool<I, O> {
    private static final ObjectMapper ARGUMENTS_MAPPER = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .withCoercionConfigDefaults(config -> {
                for (CoercionInputShape shape : List.of(CoercionInputShape.Integer, CoercionInputShape.Float,
                        CoercionInputShape.String, CoercionInputShape.Boolean)) {
                    config.setCoercion(shape, CoercionAction.Fail);
                }
            }).build();
    @Getter
    private final ToolDefinition toolDefinition;

    AbstractGiteaTool(ToolDefinition toolDefinition, Class<I> inputType) {
        super(inputType);
        this.toolDefinition = toolDefinition;
    }

    static ToolDefinition definition(String name, String description, Class<?> input) {
        return ToolDefinition.builder().name(name).description(description)
                .inputSchema(JsonSchemaGenerator.generateForType(input)).build();
    }

    @Override
    public String call(String input) {
        throw error(missingToolContext(), null);
    }

    private static GitRepositoryException missingToolContext() {
        return new GitRepositoryException("MISSING_TOOL_CONTEXT", "请从聊天轮次调用该工具。");
    }

    @Override
    public String call(String input, ToolContext context) {
        try {
            return super.call(input, context);
        } catch (GitRepositoryException failure) {
            throw error(failure, null);
        }
    }

    @Override
    protected I parse(String json) {
        try {
            I input = json == null ? null : ARGUMENTS_MAPPER.readValue(json, inputType);
            if (input != null) return input;
        } catch (JsonProcessingException invalid) {
            // 输入错误回执不包含用户原文。
        }
        throw new GitRepositoryException("INVALID_ARGUMENT", "请按 " + toolDefinition.name() + " 的参数定义提供 JSON 对象。");
    }

    ToolExecutionException error(GitRepositoryException failure, GitRepositorySnapshot snapshot) {
        GitToolError result = new GitToolError(failure.code(), failure.getMessage(), failure.missingFields(),
                snapshot == null ? null : snapshot.target.repositoryName(),
                snapshot == null ? null : snapshot.target.branchName(),
                snapshot == null ? null : snapshot.baseCommitSha);
        return new ToolExecutionException(toolDefinition, new IllegalArgumentException(JSON_HELPER.toJson(result), failure));
    }
}
