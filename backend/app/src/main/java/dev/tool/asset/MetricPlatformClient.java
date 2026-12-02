package dev.tool.asset;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.util.json.JsonParser;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** 使用静态只读凭据调用指标平台，同一轮的查询固定到一个构建。 */
@Component
public final class MetricPlatformClient {
    private static final String CONTEXT = "metricPlatformTurn";
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final TypeReference<HashMap<String, Object>> ARGUMENTS = new TypeReference<>() { };
    private static final Map<String, List<String>> FIELDS = Map.of(
            "search_assets", List.of("items", "nextCursor"),
            "search_metrics", List.of("items", "nextCursor"),
            "get_metric_definition", List.of("resourceId", "queryName", "label", "description", "queryNameUnique", "metricType", "definition", "unit"),
            "list_metric_dimensions", List.of("metrics", "dimensions"),
            "read_resource_source", List.of("resourceId", "source"));
    private static final Set<String> ERROR_CODES = Set.of("DEPLOYMENT_CHANGED", "UNDEPLOYED", "FORBIDDEN",
            "NOT_FOUND", "INVALID_ARGUMENT", "UNAVAILABLE", "SOURCE_UNAVAILABLE", "ARTIFACT_UNAVAILABLE",
            "RESOURCE_NOT_FOUND", "RESULT_TOO_LARGE", "INVALID_CURSOR");

    private final ObjectMapper json;
    private final AssetSearchCursors cursors;
    private final String baseUrl;
    private final String token;
    private final UUID environment;

    MetricPlatformClient(ObjectMapper json, AssetSearchCursors cursors,
                         @Value("${chat.platform.url}") String baseUrl, @Value("${chat.platform.token}") String token,
                         @Value("${chat.platform.environment-id}") String environment) {
        this.json = json;
        this.cursors = cursors;
        this.baseUrl = baseUrl;
        this.token = token;
        this.environment = environment.isBlank() ? null : UUID.fromString(environment);
    }

    private static final class Turn {
        final UUID session;
        UUID build;
        Turn(UUID session) { this.session = session; }
    }

    public static Map<String, Object> turnContext(UUID session) {
        return Map.of(CONTEXT, new Turn(session));
    }

    String call(String name, Object input, ToolContext context) {
        if (environment == null || token.isBlank()) return JsonParser.toJson("请配置指标平台的环境 ID 和只读令牌。");
        Turn turn = context != null && context.getContext().get(CONTEXT) instanceof Turn scoped ? scoped : new Turn(null);
        Map<String, Object> args = json.convertValue(input, ARGUMENTS);
        args.values().removeIf(Objects::isNull);
        synchronized (turn) {
            try {
                return query(name, args, turn);
            } catch (PlatformFailure failure) {
                return JsonParser.toJson(failure.getMessage());
            } catch (RuntimeException unavailable) {
                // SDK 异常可能含请求头或平台地址，仅返回可公开的诊断。
                return JsonParser.toJson("无法读取指标平台，请检查平台连接、凭据和响应。");
            }
        }
    }

    private String query(String name, Map<String, Object> args, Turn turn) {
        String cursor = (String) args.remove("cursor");
        Map<String, Object> filters = new HashMap<>(args);
        filters.remove("limit");
        boolean search = name.equals("search_metrics") || name.equals("search_assets");
        var transport = HttpClientStreamableHttpTransport.builder(baseUrl).endpoint("/api/mcp")
                .openConnectionOnStartup(false).connectTimeout(TIMEOUT)
                .requestBuilder(HttpRequest.newBuilder().timeout(TIMEOUT).header("Authorization", "Bearer " + token))
                .build();
        try (McpSyncClient client = McpClient.sync(transport).requestTimeout(TIMEOUT).initializationTimeout(TIMEOUT).build()) {
            client.initialize();
            client.listTools();
            if (turn.build == null && (!search || cursor != null && !cursor.isBlank())) {
                turn.build = activeBuild(client);
            }
            if (cursor != null && !cursor.isBlank()) {
                args.put("cursor", cursors.resolve(turn.session, turn.build, name, filters, cursor));
            }
            args.put("environmentId", environment.toString());
            if (turn.build != null) args.put("expectedBuildId", turn.build.toString());
            JsonNode upstream = invoke(client, name, args);
            JsonNode scope = upstream.path("scope");
            UUID build = UUID.fromString(scope.path("buildId").asText());
            if (!environment.toString().equals(scope.path("environmentId").asText()) || turn.build != null && !turn.build.equals(build)) {
                throw new PlatformFailure("平台回执与请求的环境或构建不符");
            }
            ObjectNode result = json.createObjectNode();
            for (String field : FIELDS.get(name)) {
                if (!upstream.has(field)) throw new PlatformFailure("指标平台回执缺少必需字段");
                result.set(field, upstream.get(field));
            }
            turn.build = build;
            if (search && !result.path("nextCursor").isNull()) {
                result.put("nextCursor", cursors.save(turn.session, build, name, filters, result.get("nextCursor").asText()));
            }
            if (name.equals("search_assets")) result.put("access", (String) args.getOrDefault("access", "ALL"));
            return result.toString();
        }
    }

    private UUID activeBuild(McpSyncClient client) {
        for (JsonNode item : invoke(client, "list_query_environments", Map.of()).path("items")) {
            if (environment.toString().equals(item.path("environmentId").asText()) && "READY".equals(item.path("state").asText())) {
                return UUID.fromString(item.path("activeBuildId").asText());
            }
        }
        throw new PlatformFailure("配置的环境没有可读取的生效构建");
    }

    private JsonNode invoke(McpSyncClient client, String name, Map<String, Object> args) {
        var result = client.callTool(new CallToolRequest(name, args));
        if (Boolean.TRUE.equals(result.isError())) {
            if (result.content() != null && !result.content().isEmpty() && result.content().getFirst() instanceof TextContent text) {
                JsonNode body = JsonParser.fromJson(text.text(), JsonNode.class);
                String code = body.path("code").asText("");
                if (ERROR_CODES.contains(code)) throw new PlatformFailure("指标平台返回 " + code);
            }
            throw new PlatformFailure("指标平台拒绝了工具调用");
        }
        return json.valueToTree(result.structuredContent());
    }

    static final class PlatformFailure extends RuntimeException {
        PlatformFailure(String message) { super(message); }
    }
}
