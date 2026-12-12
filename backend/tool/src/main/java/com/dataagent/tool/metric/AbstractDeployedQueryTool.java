package com.dataagent.tool.metric;

import com.dataagent.model.account.AccountException;
import com.dataagent.model.account.AccountToolContext;
import com.dataagent.tool.AbstractTool;
import lombok.Getter;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.execution.ToolExecutionException;
import org.springframework.core.io.ClassPathResource;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * 用当前账号选择已部署的构建并提交查询，返回前再次核对部署指针。
 */
abstract class AbstractDeployedQueryTool<I, O> extends AbstractTool<I, O> {
    static final int MAX_PREVIEW_LIMIT = 100000;
    static final JsonMapper JSON_MAPPER = DeployedQueryClient.JSON_MAPPER;

    @Getter
    private final ToolDefinition toolDefinition;
    private final DeployedQueryClient queryClient;
    private final Function<UUID, String> platformTokenProvider;

    AbstractDeployedQueryTool(Class<I> inputType, String name, String description, String schemaResourceName, String platformUrl,
            Function<UUID, String> platformTokenProvider) throws IOException {
        super(inputType);
        this.queryClient = new DeployedQueryClient(platformUrl);
        this.platformTokenProvider = platformTokenProvider;
        toolDefinition = ToolDefinition.builder().name(name).description(description)
                .inputSchema(JSON_MAPPER.readTree(new ClassPathResource("metric-platform/" + schemaResourceName)
                        .getContentAsString(StandardCharsets.UTF_8)).toString()).build();
    }

    @Override
    public String call(String input, ToolContext context) {
        account(context);
        return super.call(input, context);
    }

    AccountToolContext account(ToolContext context) {
        if (context == null || !(context.getContext().get(AccountToolContext.TOOL_CONTEXT_KEY) instanceof AccountToolContext account)) {
            throw error("请从已登录的聊天会话查询数据。");
        }
        return account;
    }

    @Override
    protected I parse(String toolInput) {
        ObjectNode arguments;
        try {
            arguments = JSON_MAPPER.readValue(toolInput, ObjectNode.class);
            if (arguments == null) {
                throw error("查询参数须为 JSON 对象。");
            }
        } catch (JacksonException invalid) {
            throw error("查询参数须为 JSON 对象。");
        }
        return parseArguments(arguments);
    }

    abstract I parseArguments(ObjectNode input);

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

    // 只提取类型匹配的值，保留显式 null 和类型不符的原值，供原有校验或平台处理。
    static String takeText(ObjectNode input, String name) {
        return input.path(name).isString() ? input.remove(name).asString() : null;
    }

    static Integer takeLimit(ObjectNode input) {
        JsonNode limit = input.path("limit");
        return limit.isIntegralNumber() && limit.canConvertToInt() ? input.remove("limit").intValue() : null;
    }

    static Map<String, JsonNode> remainingFields(ObjectNode input) {
        Map<String, JsonNode> fields = new LinkedHashMap<>();
        input.properties().forEach(entry -> fields.put(entry.getKey(), entry.getValue()));
        return fields;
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
