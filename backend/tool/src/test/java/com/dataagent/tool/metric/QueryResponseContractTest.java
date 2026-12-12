package com.dataagent.tool.metric;

import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.metric.QueryScope;
import com.dataagent.model.metric.QuerySqlResponse;
import com.dataagent.tool.git.GiteaClient;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.junit.jupiter.api.Assertions.*;

class QueryResponseContractTest {
    private static final JsonMapper JSON = DeployedQueryClient.JSON_MAPPER;
    private static final String ENV = "00000000-0000-4000-8000-000000000010";
    private static final String BUILD = "00000000-0000-4000-8000-000000000011";
    private static final String SQL_RESULT = """
            {"buildId":"%s","commitSha":"abc123","columns":[{"name":"amount","type":"DECIMAL","scale":2}],
             "rows":[[123456789012345678.91],[0],[null]],"resultTruncated":false,"extra":{"value":null}}
            """.formatted(BUILD);
    private static final String METRIC_RESULT = """
            {"buildId":"%s","businessTimezone":"Asia/Shanghai","normalizedTimeRange":{"from":"2026-01-01"},
             "rows":[],"resultTruncated":null,"extra":123,"scope":{"old":true}}
            """.formatted(BUILD);
    private final ToolContext context = new ToolContext(Map.of(AccountToolContext.TOOL_CONTEXT_KEY,
            new AccountToolContext(UUID.randomUUID(), "org/repo", "git-token", 1, null)));
    private HttpServer server;
    private QuerySqlTool sql;
    private QueryMetricsTool metrics;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String asset = """
                {"kind":"%s","buildId":"%s","environmentName":"生产",
                 "target":{"environmentId":"%s","repository":"org/repo","branchName":"main"}}
                """;
        server.createContext("/api/v1/assets", ex -> respond(ex, 200, "[" + asset.formatted("DATASET", BUILD, ENV)
                + "," + asset.formatted("METRIC", BUILD, ENV) + "]"));
        String base = "/api/dbt/builds/" + BUILD;
        server.createContext(base + "/sql-queries", ex -> respond(ex, 200, SQL_RESULT));
        server.createContext(base + "/queries", ex -> {
            JsonNode request = JSON.readTree(ex.getRequestBody());
            if ("EXPLAIN".equals(request.path("mode").asString())) {
                respond(ex, 200, "{\"buildId\":\"" + BUILD + "\",\"sql\":\"select 1\"}");
            } else {
                respond(ex, 200, METRIC_RESULT);
            }
        });
        server.createContext("/api/dbt/deployments/current", ex -> respond(ex, 200, "{\"activeBuildId\":\"" + BUILD + "\"}"));
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        sql = new QuerySqlTool(url, id -> "platform-token", new GiteaClient(url + "/api/v1"));
        metrics = new QueryMetricsTool(url, id -> "platform-token");
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void keepsPlatformPayloads() {
        String sqlText = sql.call("{\"environmentId\":\"" + ENV + "\",\"sql\":\"select amount from orders\"}", context);
        JsonNode expectedSql = JSON.readTree(SQL_RESULT);
        assertEquals(expectedSql, JSON.readTree(sqlText));
        assertTrue(sqlText.contains("123456789012345678.91"));
        assertEquals(2, JSON.readTree(sqlText).at("/columns/0/scale").asInt());

        ObjectNode input = JSON.createObjectNode().put("environmentId", ENV);
        input.putArray("metrics").add("sales_amount");
        ObjectNode expected = (ObjectNode) JSON.readTree(METRIC_RESULT);
        expected.putObject("scope").put("buildId", BUILD).put("environmentId", ENV)
                .put("environmentName", "生产").put("businessTimezone", "Asia/Shanghai");
        assertEquals(expected, JSON.readTree(metrics.call(input.toString(), context)));

        input.put("mode", "EXPLAIN");
        JsonNode explain = JSON.readTree(metrics.call(input.toString(), context));
        assertEquals(BUILD, explain.at("/scope/buildId").asString());
        assertEquals("select 1", explain.path("sql").asString());
        assertTrue(explain.at("/scope/businessTimezone").isNull());
        assertFalse(explain.has("businessTimezone"));
        assertFalse(explain.has("rows"));
    }

    @Test
    void mapsKnownFieldsAndKeepsExtensions() {
        ObjectNode raw = (ObjectNode) JSON.readTree(SQL_RESULT);
        QuerySqlResponse result = QueryResponseMapper.sql(raw);
        assertEquals("amount", result.columns().get(0).name());
        assertEquals("DECIMAL", result.columns().get(0).type());
        assertTrue(result.rows().get(2).get(0).isNull());
        assertEquals(JSON.readTree(SQL_RESULT), JSON.valueToTree(result));

        ObjectNode rawMetrics = (ObjectNode) JSON.readTree(METRIC_RESULT);
        QueryScope scope = new QueryScope(ENV, "生产", BUILD, rawMetrics.get("businessTimezone"));
        ObjectNode expected = rawMetrics.deepCopy();
        expected.set("scope", JSON.valueToTree(scope));
        assertEquals(expected, JSON.valueToTree(QueryResponseMapper.metrics(rawMetrics, scope)));
        ObjectNode unusual = (ObjectNode) JSON.readTree("""
                {"buildId":"b","columns":["amount"],"rows":[],"commitSha":null,"resultTruncated":"unknown","message":null}
                """);
        assertEquals(unusual, JSON.valueToTree(QueryResponseMapper.sql(unusual.deepCopy())));
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        try (exchange) {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }
}
