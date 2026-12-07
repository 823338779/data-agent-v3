package com.dataagent.app.config;

import com.dataagent.model.account.AccountToolContext;
import com.dataagent.tool.metric.QueryMetricsTool;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.execution.ToolExecutionException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class QueryMetricsToolTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final List<String> paths = new CopyOnWriteArrayList<>();

    @Test
    void toolRegistrationUsesOnlyItsLocalDefinition() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                paths.add(exchange.getRequestURI().getPath());
                exchange.sendResponseHeaders(404, -1);
            }
        });
        server.start();
        try {
            QueryMetricsTool tool = new QueryMetricsTool("http://127.0.0.1:" + server.getAddress().getPort(), id -> "unused");
            assertThat(tool.getToolDefinition().name()).isEqualTo("query_metrics");
            assertThat(paths).isEmpty();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void callsOnlyThePublishedAssetAndBuildQueryHttpEndpoints() throws IOException {
        UUID user = UUID.randomUUID();
        UUID env = UUID.randomUUID();
        UUID build = UUID.fromString("00000000-0000-4000-8000-000000000011");
        String queryPath = "/api/dbt/builds/" + build + "/queries";
        Map<String, Object> query = Map.of("environmentId", env, "metrics", List.of("sales_amount"),
                "expectedBuildId", build, "groupBy", List.of(Map.of("optionId", "order-month", "grain", "month")));
        BigDecimal amount = new BigDecimal("123456789012345678.91");
        AtomicReference<JsonNode> submitted = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                paths.add(exchange.getRequestMethod() + " " + path);
                if (!"Bearer platform-test-token".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    exchange.sendResponseHeaders(401, -1);
                } else if ("/api/v1/assets".equals(path)) {
                    respond(exchange, List.of(Map.of("target", Map.of("environmentId", env, "repository", "org/repo", "branchName", "main"), "kind", "METRIC",
                            "environmentName", "生产", "buildId", build, "name", "sales_amount")));
                } else if (queryPath.equals(path)) {
                    submitted.set(JSON.readTree(exchange.getRequestBody()));
                    respond(exchange, Map.of("buildId", build, "businessTimezone", "Asia/Shanghai",
                            "rows", List.of(List.of(amount))));
                } else if ("/api/dbt/deployments/current".equals(path)) {
                    respond(exchange, Map.of("activeBuildId", build));
                } else {
                    exchange.sendResponseHeaders(404, -1);
                }
            }
        });
        server.start();
        try {
            QueryMetricsTool tool = new QueryMetricsTool("http://127.0.0.1:" + server.getAddress().getPort(),
                    id -> user.equals(id) ? "platform-test-token" : "other-user-token");
            AccountToolContext account = new AccountToolContext(user, "team/metrics", "git-test-token", 1, null);
            ToolContext context = new ToolContext(Map.of(AccountToolContext.KEY, account));
            String input = JSON.writeValueAsString(query);
            String output = tool.call(input, context);
            assertThat(output).contains(amount.toPlainString());
            assertThat(JSON.readTree(output).at("/scope/buildId").asString()).isEqualTo(build.toString());
            assertThat(paths).containsExactly("GET /api/v1/assets", "POST " + queryPath, "GET /api/dbt/deployments/current");
            assertThat(submitted.get()).isEqualTo(JSON.valueToTree(Map.of("metrics", query.get("metrics"),
                    "groupBy", query.get("groupBy"), "mode", "QUERY", "limit", 1000)));

            assertThatThrownBy(() -> tool.call(input.replace(build.toString(), UUID.randomUUID().toString()), context))
                    .isInstanceOf(ToolExecutionException.class).hasMessageContaining("DEPLOYMENT_CHANGED");
            assertThat(paths).containsExactly("GET /api/v1/assets", "POST " + queryPath,
                    "GET /api/dbt/deployments/current", "GET /api/v1/assets");
            assertThatThrownBy(() -> tool.call(input)).hasMessageContaining("已登录");
            AccountToolContext other = new AccountToolContext(UUID.randomUUID(), null, null, 0, null);
            assertThatThrownBy(() -> tool.call(input, new ToolContext(Map.of(AccountToolContext.KEY, other))))
                    .hasMessageContaining("更换").hasMessageNotContaining("other-user-token");

            paths.clear();
            List<String> metrics = List.of("successful_refund_amount", "sales_amount");
            Map<String, Object> bindings = Map.of("sales_amount", Map.of("dimension", "user__province"),
                    "successful_refund_amount", Map.of("dimension", "store__province"));
            tool.call(JSON.writeValueAsString(Map.of("environmentId", env, "metrics", metrics,
                    "mode", "EXPLAIN", "groupBy", List.of(Map.of("dimension", "metric_time__day", "grain", "month"),
                            Map.of("name", "province", "bindings", bindings)),
                    "filters", List.of(Map.of("dimension", "store__province", "operator", "=", "value", "上海")),
                    "orderBy", List.of(Map.of("fieldId", "metric_time__day", "direction", "ASC"),
                            Map.of("fieldId", "province", "direction", "ASC"),
                            Map.of("fieldId", "sales_amount", "direction", "DESC")))), context);
            // 期望 ID 由 MetricFlow 服务的 resolve_dimensions 生成，覆盖组合与单指标作用域。
            String timeId = "9bcd4d2095b962dca7782b906b9a9ba128b553f796bdf96a1709926bc6aec972";
            JsonNode body = submitted.get();
            assertThat(body.at("/groupBy/0/optionId").asString()).isEqualTo(timeId);
            assertThat(body.at("/groupBy/0/grain").asString()).isEqualTo("month");
            assertThat(body.at("/filters/0/optionId").asString())
                    .isEqualTo("95b086eb47486335dab9d2f1ed0037792103de47f470b8a59f50969f819f09de");
            assertThat(body.at("/groupBy/1/bindings/sales_amount/optionId").asString())
                    .isEqualTo("eef2a49b1a2f83c537245349e119b720db9514177008313e620c017145e34534");
            assertThat(body.at("/groupBy/1/bindings/successful_refund_amount/optionId").asString())
                    .isEqualTo("580feaaac21f261207c36121394403a210cbe5f3daa296d5d5a428bf357599df");
            assertThat(body.at("/orderBy/0/fieldId").asString()).isEqualTo(timeId);
            assertThat(body.at("/orderBy/1/fieldId").asString()).isEqualTo("province");
            assertThat(body.at("/orderBy/2/fieldId").asString()).isEqualTo("sales_amount");
            assertThat(body.toString()).doesNotContain("\"dimension\"");
            assertThat(paths).containsExactly("GET /api/v1/assets", "POST " + queryPath, "GET /api/dbt/deployments/current");
        } finally {
            server.stop(0);
        }
    }

    private static void respond(HttpExchange exchange, Object value) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(value);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
}
