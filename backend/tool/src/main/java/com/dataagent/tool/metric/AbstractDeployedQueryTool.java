package com.dataagent.tool.metric;

import com.dataagent.model.account.AccountException;
import com.dataagent.model.account.AccountToolContext;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.execution.ToolExecutionException;
import org.springframework.core.io.ClassPathResource;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * 用当前账号选择已部署的构建并提交查询，返回前再次核对部署指针。
 */
abstract class AbstractDeployedQueryTool implements ToolCallback {
    static final int MAX_PREVIEW_LIMIT = 100000;
    static final JsonMapper JSON_MAPPER = DeployedQueryClient.JSON_MAPPER;

    private final ToolDefinition definition;
    private final DeployedQueryClient queryClient;
    private final Function<UUID, String> platformTokenProvider;

    AbstractDeployedQueryTool(String name, String description, String schemaResourceName, String platformUrl,
            Function<UUID, String> platformTokenProvider) throws IOException {
        this.queryClient = new DeployedQueryClient(platformUrl);
        this.platformTokenProvider = platformTokenProvider;
        definition = ToolDefinition.builder().name(name).description(description)
                .inputSchema(JSON_MAPPER.readTree(new ClassPathResource("metric-platform/" + schemaResourceName)
                        .getContentAsString(StandardCharsets.UTF_8)).toString()).build();
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return definition;
    }

    @Override
    public String call(String toolInput) {
        throw error("请从已登录的聊天会话查询数据。");
    }

    @Override
    public String call(String toolInput, ToolContext context) {
        if (context == null || !(context.getContext().get(AccountToolContext.TOOL_CONTEXT_KEY) instanceof AccountToolContext account)) {
            return call(toolInput);
        }
        ObjectNode arguments;
        try {
            arguments = JSON_MAPPER.readValue(toolInput, ObjectNode.class);
            if (arguments == null) {
                throw error("查询参数须为 JSON 对象。");
            }
        } catch (JacksonException invalid) {
            throw error("查询参数须为 JSON 对象。");
        }
        String platformToken;
        try {
            platformToken = platformTokenProvider.apply(account.userId());
        } catch (AccountException failure) {
            throw error(failure.code() + " " + failure.getMessage());
        }
        return query(arguments, platformToken, account);
    }

    abstract String query(ObjectNode arguments, String platformToken, AccountToolContext account);

    JsonNode deployedAsset(ObjectNode arguments, String platformToken, String kind, Predicate<JsonNode> matchesTarget) {
        JsonNode environment = arguments.remove("environmentId");
        JsonNode expected = arguments.remove("expectedBuildId");
        if (environment == null || !environment.isString()) {
            throw error("请提供目标环境 UUID。");
        }
        UUID environmentId = UUID.fromString(environment.asString());
        UUID expectedBuildId = expected != null && expected.isString() ? UUID.fromString(expected.asString()) : null;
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
        return new ToolExecutionException(definition, new IllegalArgumentException(message));
    }
}
