package com.dataagent.tool.metric;

import com.dataagent.model.account.AccountFailure;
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
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Collection;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Function;

/** 用当前用户的平台身份查询已部署的 dbt 指标。 */
public final class QueryMetricsTool implements ToolCallback {
    private static final String NAME = "query_metrics";
    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();
    private final ToolDefinition definition;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final String platformUrl;
    private final Function<UUID, String> tokenForUser;

    public QueryMetricsTool(String platformUrl, Function<UUID, String> tokenForUser) throws IOException {
        this.platformUrl = platformUrl;
        this.tokenForUser = tokenForUser;
        this.definition = ToolDefinition.builder().name(NAME)
                .description("通过指标平台查询目标环境已部署的 dbt 语义指标。使用 dbt 指标的查询名，"
                        + "分组和筛选传入从 Git 仓库 YAML 模型推导的 MetricFlow 维度路径，工具按生效构建转换。"
                        + "同一分析续查时把结果的 scope.buildId 传入 expectedBuildId。")
                .inputSchema(JSON.readTree(new ClassPathResource("metric-platform/query-metrics.schema.json")
                        .getContentAsString(StandardCharsets.UTF_8)).toString()).build();
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return definition;
    }

    @Override
    public String call(String toolInput) {
        throw error("请从已登录的聊天会话查询指标。");
    }

    @Override
    public String call(String toolInput, ToolContext context) {
        if (context == null || !(context.getContext().get(AccountToolContext.KEY) instanceof AccountToolContext account)) {
            return call(toolInput);
        }
        ObjectNode arguments;
        try {
            arguments = JSON.readValue(toolInput, ObjectNode.class);
        } catch (JacksonException invalid) {
            throw error("指标查询参数须为 JSON 对象。");
        }
        String token;
        try {
            token = tokenForUser.apply(account.userId());
        } catch (AccountFailure failure) {
            throw error(failure.code() + " " + failure.getMessage());
        }
        return query(arguments, token);
    }

    private String send(HttpRequest request) {
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return switch (response.statusCode()) {
                case 200 -> response.body();
                case 401 -> throw error("指标平台拒绝了令牌，请在账号设置中更换。");
                case 403 -> throw error("当前平台账号无权执行指标查询。");
                default -> throw error("指标平台查询失败（HTTP " + response.statusCode() + "）：" + response.body());
            };
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw error("指标查询已中断。");
        } catch (IOException failure) {
            throw error("无法连接指标平台，请检查服务地址和连接状态。");
        }
    }

    /** 资产目录返回部署环境对应的构建，查询接口按该构建执行并检查当前账号权限。 */
    private String query(ObjectNode arguments, String token) {
        JsonNode environment = arguments.remove("environmentId");
        JsonNode expected = arguments.remove("expectedBuildId");
        if (environment == null || !environment.isString()) throw error("请提供目标环境 UUID。");
        String environmentId = environment.asString();
        JsonNode assets = JSON.readTree(send(request("/api/v1/assets", token).GET().build()));
        String build = null;
        JsonNode deployedAsset = null;
        for (JsonNode asset : assets) {
            if (!environmentId.equals(asset.at("/target/environmentId").asString())
                    || !"METRIC".equals(asset.path("kind").asString())) continue;
            String candidate = asset.path("buildId").asString();
            if (build != null && !build.equals(candidate)) throw error("该环境包含多个指标构建，请核对部署目标。");
            build = candidate;
            deployedAsset = asset;
        }
        if (expected != null && !expected.asString().equals(build)) throw error("DEPLOYMENT_CHANGED：环境的指标构建已切换。");
        if (deployedAsset == null) throw error("该环境没有已发布的指标资产。");
        if (!arguments.has("mode")) arguments.put("mode", "QUERY");
        if (!arguments.has("limit")) arguments.put("limit", 1000);
        if (!Set.of("QUERY", "EXPLAIN").contains(arguments.path("mode").asString())) {
            throw error("指标查询模式须为 QUERY 或 EXPLAIN。");
        }
        resolveDimensionPaths(arguments, build);
        String body = JSON.writeValueAsString(arguments);
        HttpRequest post = request("/api/dbt/builds/" + UUID.fromString(build) + "/queries", token)
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build();
        ObjectNode result = (ObjectNode) JSON.readTree(send(post));
        if (!build.equals(result.path("buildId").asString())) throw error("平台回执的构建与查询目标不一致。");
        JsonNode target = deployedAsset.path("target");
        String deployment = "/api/dbt/deployments/current?environmentId=" + UUID.fromString(environmentId)
                + "&repository=" + URLEncoder.encode(target.path("repository").asString(), StandardCharsets.UTF_8)
                + "&branchName=" + URLEncoder.encode(target.path("branchName").asString(), StandardCharsets.UTF_8);
        JsonNode current = JSON.readTree(send(request(deployment, token).GET().build()));
        if (!build.equals(current.path("activeBuildId").asString())) {
            throw error("DEPLOYMENT_CHANGED：查询期间生效构建已切换，请重新查询。");
        }
        result.putObject("scope").put("environmentId", environmentId).put("environmentName", deployedAsset.path("environmentName").asString())
                .put("buildId", build).set("businessTimezone", result.path("businessTimezone"));
        return JSON.writeValueAsString(result);
    }

    private void resolveDimensionPaths(ObjectNode query, String build) {
        Set<String> metrics = new TreeSet<>();
        for (JsonNode metric : query.path("metrics")) metrics.add(metric.asString());
        Map<String, String> groupIds = new HashMap<>();
        for (JsonNode group : query.path("groupBy")) {
            if (group.has("bindings")) {
                for (Map.Entry<String, JsonNode> binding : group.path("bindings").properties()) {
                    resolveDimension(binding.getValue(), build, List.of(binding.getKey()));
                }
            } else if (group.has("dimension")) {
                String path = group.get("dimension").asString();
                groupIds.put(path, resolveDimension(group, build, metrics));
            }
        }
        for (JsonNode filter : query.path("filters")) resolveDimension(filter, build, metrics);
        for (JsonNode sort : query.path("orderBy")) {
            String id = groupIds.get(sort.path("fieldId").asString());
            if (id != null) ((ObjectNode) sort).put("fieldId", id);
        }
    }

    private String resolveDimension(JsonNode selection, String build, Collection<String> metrics) {
        if (!selection.has("dimension")) return null;
        ObjectNode item = (ObjectNode) selection;
        String path = item.remove("dimension").asString();
        // 与 MetricFlow resolve_dimensions 一致：紧凑 JSON [构建, 排序去重的指标名, 原生维度路径]。
        byte[] identity = JSON.writeValueAsBytes(List.of(build, metrics, path));
        try {
            String id = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(identity));
            item.put("optionId", id);
            return id;
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private HttpRequest.Builder request(String path, String token) {
        return HttpRequest.newBuilder(URI.create(platformUrl).resolve(path)).timeout(TIMEOUT)
                .header("Authorization", "Bearer " + token).header("Accept", "application/json");
    }

    private ToolExecutionException error(String message) {
        return new ToolExecutionException(definition, new IllegalArgumentException(message));
    }
}
