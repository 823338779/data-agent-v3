package com.dataagent.app.config;

import com.dataagent.model.account.AccountToolContext;
import com.dataagent.tool.git.GiteaClient;
import com.dataagent.tool.metric.QuerySqlTool;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class QuerySqlToolTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final UUID user = UUID.randomUUID(), environment = UUID.randomUUID(), build = UUID.randomUUID();
    private final String sql = "SELECT order_id, amount FROM orders ORDER BY order_id";
    private final ObjectNode input = JSON.createObjectNode().put("environmentId", environment.toString()).put("sql", sql);
    private final ToolContext context = new ToolContext(Map.of(AccountToolContext.KEY,
            new AccountToolContext(user, "team/models", "git-token", 1, null)));
    private final List<String> paths = new CopyOnWriteArrayList<>();
    private UUID current = build;
    private int queryStatus = 200;
    private JsonNode submitted;
    private HttpServer server;
    private QuerySqlTool tool;

    @BeforeEach
    void startPlatform() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::respond);
        server.start();
        tool = new QuerySqlTool("http://127.0.0.1:" + server.getAddress().getPort(),
                id -> user.equals(id) ? "platform-token" : "wrong-token",
                new GiteaClient("https://git.test/api/v1"));
    }

    @AfterEach
    void stopPlatform() {
        server.stop(0);
    }

    @Test
    void sendsOnlySqlAndLimitForBoundRepositoryDatasetAndChecksItsDeployment() {
        String result = tool.call(input.toString(), context);
        assertThat(submitted).isEqualTo(JSON.valueToTree(Map.of("sql", sql, "limit", 1000)));
        assertThat(paths).containsExactly("GET /api/v1/assets", "POST /api/dbt/builds/" + build + "/sql-queries",
                "GET /api/dbt/deployments/current");
        assertThat(result).contains("123456789012345678.91");
        assertThat(JSON.readTree(result).propertyNames()).containsExactlyInAnyOrder(
                "buildId", "commitSha", "columns", "rows", "resultTruncated");
        input.put("expectedBuildId", build.toString()).put("limit", 10000);
        tool.call(input.toString(), context);
        assertThat(submitted).isEqualTo(JSON.valueToTree(Map.of("sql", sql, "limit", 10000)));
    }

    @Test
    void rejectsUnknownFieldsAndInvalidLimitsBeforeHttp() {
        for (String value : List.of("-1", "0", "10001", "1.5", "\"1\"", "4294967297")) {
            input.set("limit", JSON.readTree(value));
            assertThatThrownBy(() -> tool.call(input.toString(), context)).hasMessageContaining("limit");
        }
        input.remove("limit");
        input.put("mode", "EXPLAIN");
        assertThatThrownBy(() -> tool.call(input.toString(), context)).hasMessageContaining("mode");
        input.remove("mode");
        input.put("sql", " ");
        assertThatThrownBy(() -> tool.call(input.toString(), context)).hasMessageContaining("sql");
        input.put("sql", "列".repeat(65537));
        assertThatThrownBy(() -> tool.call(input.toString(), context)).hasMessageContaining("65536");
        assertThatThrownBy(() -> tool.call(input.toString())).hasMessageContaining("已登录");
        assertThat(paths).isEmpty();
    }

    @Test
    void reportsStaleDeploymentsAndPlatformPermissionFailure() {
        input.put("expectedBuildId", UUID.randomUUID().toString());
        assertThatThrownBy(() -> tool.call(input.toString(), context)).hasMessageContaining("DEPLOYMENT_CHANGED");
        assertThat(paths).containsExactly("GET /api/v1/assets");
        input.remove("expectedBuildId");
        current = UUID.randomUUID();
        assertThatThrownBy(() -> tool.call(input.toString(), context)).hasMessageContaining("DEPLOYMENT_CHANGED");
        queryStatus = 403;
        assertThatThrownBy(() -> tool.call(input.toString(), context)).hasMessageContaining("无权");
        queryStatus = 410;
        assertThatThrownBy(() -> tool.call(input.toString(), context)).hasMessageContaining("DEPLOYMENT_CHANGED");
    }

    @Test
    void neverPostsSqlWhenNoDatasetMatchesTheBoundRepository() {
        AccountToolContext other = new AccountToolContext(user, "team/unpublished", "git-token", 1, null);
        ToolContext otherContext = new ToolContext(Map.of(AccountToolContext.KEY, other));
        assertThatThrownBy(() -> tool.call(input.toString(), otherContext)).hasMessageContaining("没有匹配");
        assertThat(paths).containsExactly("GET /api/v1/assets");
    }

    private Map<String, Object> asset(String kind, String repository, UUID buildId) {
        return Map.of("kind", kind, "target", Map.of("environmentId", environment,
                "repository", repository, "branchName", "main"), "buildId", buildId);
    }

    private void respond(HttpExchange exchange) throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getPath();
            paths.add(exchange.getRequestMethod() + " " + path);
            if (!"Bearer platform-token".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                exchange.sendResponseHeaders(401, -1);
                return;
            }
            Object response;
            if (path.equals("/api/v1/assets")) {
                response = List.of(asset("METRIC", "team/models", UUID.randomUUID()),
                        asset("DATASET", "team/other", UUID.randomUUID()),
                        asset("DATASET", "https://elsewhere.test/team/models.git", UUID.randomUUID()),
                        asset("DATASET", "https://git.test/team/models.git", build));
            } else if (path.equals("/api/dbt/builds/" + build + "/sql-queries")) {
                if (queryStatus != 200) {
                    exchange.sendResponseHeaders(queryStatus, -1);
                    return;
                }
                submitted = JSON.readTree(exchange.getRequestBody());
                response = Map.of("buildId", build, "commitSha", "abc123", "columns",
                        List.of(Map.of("name", "amount", "type", "DECIMAL")), "rows",
                        List.of(List.of(new BigDecimal("123456789012345678.91"))), "resultTruncated", false);
            } else if (path.equals("/api/dbt/deployments/current")) {
                response = Map.of("activeBuildId", current);
            } else {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            byte[] bytes = JSON.writeValueAsBytes(response);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }
}
