package com.dataagent.tool.git;

import com.dataagent.model.git.GitRepositoryException;
import com.dataagent.model.git.GitToolError;
import com.dataagent.tool.AbstractTool;
import com.dataagent.tool.git.helpers.GitChangeSetService;
import com.dataagent.tool.git.helpers.GitRepositorySnapshot;
import com.dataagent.tool.git.helpers.GitToolContext;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.util.List;
import java.util.function.Function;
import lombok.Getter;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.execution.ToolExecutionException;

/** Gitea 工具共享上下文和错误回执。 */
public abstract class AbstractGiteaTool<I, O> extends AbstractTool<I, O> {
    private static final ObjectMapper ARGUMENTS_MAPPER = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .withCoercionConfigDefaults(config -> {
                for (CoercionInputShape shape : List.of(CoercionInputShape.Integer, CoercionInputShape.Float,
                        CoercionInputShape.String, CoercionInputShape.Boolean)) {
                    config.setCoercion(shape, CoercionAction.Fail);
                }
            }).build();

    final GitChangeSetService git;
    private final Class<I> inputType;
    @Getter
    private final ToolDefinition toolDefinition;

    AbstractGiteaTool(GitChangeSetService git, Class<I> inputType, String name, String description) {
        this.git = git;
        this.inputType = inputType;
        this.toolDefinition = ToolDefinition.builder().name(name).description(description)
                .inputSchema(JsonSchemaGenerator.generateForType(inputType)).build();
    }

    @Override
    protected final I parse(String json) {
        try {
            I input = json == null ? null : ARGUMENTS_MAPPER.readValue(json, inputType);
            if (input != null) return input;
        } catch (JsonProcessingException invalid) {
            // 输入错误回执不包含用户原文。
        }
        throw new GitRepositoryException("INVALID_ARGUMENT", "请按 " + toolDefinition.name() + " 的参数定义提供 JSON 对象。");
    }

    final O withSnapshot(ToolContext context, Function<GitRepositorySnapshot, O> operation) {
        GitRepositorySnapshot snapshot = git.snapshot(GitToolContext.from(context));
        try {
            return operation.apply(snapshot);
        } catch (GitRepositoryException failure) {
            throw error(failure, snapshot);
        }
    }

    @Override
    public String call(String input) {
        throw error(missingToolContext(), null);
    }

    private static GitRepositoryException missingToolContext() {
        return new GitRepositoryException("MISSING_TOOL_CONTEXT", "请从聊天轮次调用该工具。");
    }

    @Override
    protected O executeInput(String input, ToolContext context) {
        try {
            return super.executeInput(input, context);
        } catch (GitRepositoryException failure) {
            throw error(failure, null);
        }
    }

    private ToolExecutionException error(GitRepositoryException failure, GitRepositorySnapshot snapshot) {
        GitToolError result = new GitToolError(failure.code(), failure.getMessage(), failure.missingFields(),
                snapshot == null ? null : snapshot.target.repositoryName(),
                snapshot == null ? null : snapshot.target.branchName(),
                snapshot == null ? null : snapshot.baseCommitSha);
        return new ToolExecutionException(toolDefinition, new IllegalArgumentException(JSON_HELPER.toJson(result), failure));
    }
}
