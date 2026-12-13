package com.dataagent.tool.metric;

import com.dataagent.model.account.AccountException;
import com.dataagent.model.account.AccountToolContext;
import com.dataagent.tool.AbstractTool;
import lombok.Getter;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.execution.ToolExecutionException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * 用当前账号选择已部署的构建并提交查询，返回前再次核对部署指针。
 */
abstract class AbstractDeployedQueryTool<I, O> extends AbstractTool<I, O> {
    static final int DEFAULT_LIMIT = 1000;
    static final int MAX_PREVIEW_LIMIT = 100000;
    static final JsonMapper JSON_MAPPER = DeployedQueryClient.JSON_MAPPER;

    @Getter
    private final ToolDefinition toolDefinition;
    private final DeployedQueryClient queryClient;
    private final Function<UUID, String> platformTokenProvider;

    AbstractDeployedQueryTool(ToolDefinition toolDefinition, String platformUrl, Function<UUID, String> platformTokenProvider) {
        this.toolDefinition = toolDefinition;
        this.queryClient = new DeployedQueryClient(platformUrl);
        this.platformTokenProvider = platformTokenProvider;
    }

    @Override
    protected O executeInput(String input, ToolContext context) {
        account(context);
        return super.executeInput(input, context);
    }

    AccountToolContext account(ToolContext context) {
        if (context == null || !(context.getContext().get(AccountToolContext.TOOL_CONTEXT_KEY) instanceof AccountToolContext account)) {
            throw error("请从已登录的聊天会话查询数据。");
        }
        return account;
    }

    @Override
    protected String serialize(O response) {
        return JSON_MAPPER.writeValueAsString(response);
    }

    String platformToken(AccountToolContext account) {
        try {
            return platformTokenProvider.apply(account.userId());
        } catch (AccountException failure) {
            throw error(failure.code() + " " + failure.getMessage());
        }
    }

    JsonNode deployedAsset(String environment, String expected, String platformToken, String kind,
            Predicate<JsonNode> matchesTarget) {
        if (environment == null) {
            throw error("请提供目标环境 UUID。");
        }
        UUID environmentId = UUID.fromString(environment);
        UUID expectedBuildId = expected == null ? null : UUID.fromString(expected);
        try {
            return queryClient.resolveDeployedAsset(environmentId, expectedBuildId, kind, matchesTarget, platformToken);
        } catch (RuntimeException failure) {
            throw error(failure.getMessage());
        }
    }

    ObjectNode submit(JsonNode deployedAsset, String endpoint, ObjectNode arguments, String platformToken) {
        try {
            return queryClient.executeJson(deployedAsset, endpoint, arguments, platformToken);
        } catch (RuntimeException failure) {
            throw error(failure.getMessage());
        }
    }

    ToolExecutionException error(String message) {
        return new ToolExecutionException(toolDefinition, new IllegalArgumentException(message));
    }
}
