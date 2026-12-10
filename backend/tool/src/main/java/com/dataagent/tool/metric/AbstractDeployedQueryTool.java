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
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * 用当前账号选择已部署的构建并提交查询，返回前再次核对部署指针。
 */
abstract class AbstractDeployedQueryTool implements ToolCallback {
    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    static final JsonMapper JSON_MAPPER = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();
    private final ToolDefinition definition;
    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final String platformUrl;
    private final Function<UUID, String> platformTokenProvider;

    AbstractDeployedQueryTool(String name, String description, String schemaResourceName, String platformUrl,
            Function<UUID, String> platformTokenProvider) throws IOException {
        this.platformUrl = platformUrl;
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
            if (arguments == null) throw error("查询参数须为 JSON 对象。");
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

    private String send(HttpRequest request) {
        try {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return switch (response.statusCode()) {
                case 200 -> response.body();
                case 401 -> throw error("指标平台拒绝了令牌，请在账号设置中更换。");
                case 403 -> throw error("当前平台账号无权执行该查询。");
                case 410 -> throw error("DEPLOYMENT_CHANGED：部署版本已失效，请重新查询。");
                default -> throw error("指标平台查询失败（HTTP " + response.statusCode() + "）：" + response.body());
            };
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw error("查询已中断。");
        } catch (IOException failure) {
            throw error("无法连接指标平台，请检查服务地址和连接状态。");
        }
    }

    abstract String query(ObjectNode arguments, String platformToken, AccountToolContext account);

    JsonNode deployedAsset(ObjectNode arguments, String platformToken, String kind, Predicate<JsonNode> matchesTarget) {
        JsonNode environment = arguments.remove("environmentId");
        JsonNode expected = arguments.remove("expectedBuildId");
        if (environment == null || !environment.isString()) throw error("请提供目标环境 UUID。");
        String environmentId = environment.asString();
        JsonNode assets = JSON_MAPPER.readTree(send(request("/api/v1/assets", platformToken).GET().build()));
        String buildId = null;
        JsonNode deployedAsset = null;
        for (JsonNode asset : assets) {
            if (!environmentId.equals(asset.at("/target/environmentId").asString())
                    || !kind.equals(asset.path("kind").asString())
                    || !matchesTarget.test(asset.path("target"))) continue;
            String candidateBuildId = asset.path("buildId").asString();
            if (buildId != null && !buildId.equals(candidateBuildId)) throw error("该环境包含多个匹配构建，请核对部署目标。");
            buildId = candidateBuildId;
            deployedAsset = asset;
        }
        if (expected != null && !expected.asString().equals(buildId)) throw error("DEPLOYMENT_CHANGED：环境的构建已切换。");
        if (deployedAsset == null) throw error("该环境没有匹配的已发布资产。");
        return deployedAsset;
    }

    ObjectNode submit(JsonNode deployedAsset, String endpoint, ObjectNode arguments, String platformToken) {
        String buildId = deployedAsset.path("buildId").asString();
        String body = JSON_MAPPER.writeValueAsString(arguments);
        HttpRequest post = request("/api/dbt/builds/" + UUID.fromString(buildId) + endpoint, platformToken)
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build();
        ObjectNode result = (ObjectNode) JSON_MAPPER.readTree(send(post));
        if (!buildId.equals(result.path("buildId").asString())) throw error("平台回执的构建与查询目标不一致。");
        JsonNode target = deployedAsset.path("target");
        String deploymentPath = "/api/dbt/deployments/current?environmentId=" + UUID.fromString(target.path("environmentId").asString())
                + "&repository=" + URLEncoder.encode(target.path("repository").asString(), StandardCharsets.UTF_8)
                + "&branchName=" + URLEncoder.encode(target.path("branchName").asString(), StandardCharsets.UTF_8);
        JsonNode current = JSON_MAPPER.readTree(send(request(deploymentPath, platformToken).GET().build()));
        if (!buildId.equals(current.path("activeBuildId").asString())) {
            throw error("DEPLOYMENT_CHANGED：查询期间生效构建已切换，请重新查询。");
        }
        return result;
    }

    private HttpRequest.Builder request(String path, String platformToken) {
        return HttpRequest.newBuilder(URI.create(platformUrl).resolve(path)).timeout(TIMEOUT)
                .header("Authorization", "Bearer " + platformToken).header("Accept", "application/json");
    }

    ToolExecutionException error(String message) {
        return new ToolExecutionException(definition, new IllegalArgumentException(message));
    }
}
