package com.dataagent.tool.metric;

import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.metric.MetricBinding;
import com.dataagent.model.metric.MetricDimension;
import com.dataagent.model.metric.QueryMetricsArguments;
import com.dataagent.model.metric.QueryScope;
import com.dataagent.model.metric.QuerySqlResponse;
import com.dataagent.tool.git.helpers.GiteaClient;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.execution.ToolExecutionException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.exc.JsonNodeException;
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
    private final AtomicReference<JsonNode> posted = new AtomicReference<>();
    private final AtomicReference<String> active = new AtomicReference<>(BUILD);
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
        server.createContext(base + "/sql-queries", ex -> {
            posted.set(JSON.readTree(ex.getRequestBody()));
            respond(ex, 200, SQL_RESULT);
        });
        server.createContext(base + "/queries", ex -> {
            JsonNode request = JSON.readTree(ex.getRequestBody());
            posted.set(request);
            if (request.at("/filters/0/value").isObject()) {
                respond(ex, 400, "invalid filter");
            } else if ("EXPLAIN".equals(request.path("mode").asString())) {
                respond(ex, 200, "{\"buildId\":\"" + BUILD + "\",\"sql\":\"select 1\"}");
            } else {
                respond(ex, 200, METRIC_RESULT);
            }
        });
        server.createContext("/api/dbt/deployments/current", ex -> respond(ex, 200, "{\"activeBuildId\":\"" + active.get() + "\"}"));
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
    void validatesSqlBeforeConvertingContainerMode() {
        for (String mode : new String[]{"{}", "[]"}) {
            String input = "{\"sql\":\"select 1\",\"mode\":" + mode + "}";
            assertThrows(JsonNodeException.class, () -> sql.call(input, context));
            ToolExecutionException missingSql = assertThrows(ToolExecutionException.class,
                    () -> sql.call("{\"mode\":" + mode + "}", context));
            assertTrue(missingSql.getMessage().contains("sql 须为非空"));
        }
        assertNull(posted.get());
    }

    @Test
    void preservesQueryRequestAndFailureOrder() {
        ObjectNode input = JSON.createObjectNode().put("environmentId", ENV).put("sql", "select 1");
        input.put("extra", "x");
        ToolExecutionException unknown = assertThrows(ToolExecutionException.class, () -> sql.call(input.toString(), context));
        assertTrue(unknown.getMessage().contains("SQL 查询不支持参数 extra"));
        input.remove("extra");
        for (String limit : new String[]{"null", "\"5\"", "1.5", "100001", "4294967297"}) {
            input.set("limit", JSON.readTree(limit));
            assertThrows(ToolExecutionException.class, () -> sql.call(input.toString(), context));
        }
        assertNull(posted.get());
        input.remove("limit");
        input.put("mode", "PREVIEW");
        sql.call(input.toString(), context);
        JsonNode sqlBody = posted.get();
        assertEquals(Set.of("sql", "limit"), Set.copyOf(sqlBody.propertyNames()));
        assertEquals(1000, sqlBody.path("limit").asInt());
        assertEquals("select 1", sqlBody.path("sql").asString());

        ObjectNode query = (ObjectNode) JSON.readTree("""
                {"metrics":["successful_refund_amount","sales_amount"],
                 "groupBy":[{"dimension":"metric_time__day","grain":"month"},
                   {"name":"province","bindings":{"sales_amount":{"dimension":"user__province"},
                     "successful_refund_amount":{"dimension":"store__province"}}}],
                 "filters":[{"dimension":"store__province","operator":"IN","value":[true,"上海",123456789012345678.91]}],
                 "orderBy":[{"fieldId":"metric_time__day","direction":"ASC"}],"extension":null}
                """);
        query.put("environmentId", ENV).put("expectedBuildId", BUILD);
        QueryMetricsArguments parsed = metrics.parse(query.toString());
        assertEquals("month", assertInstanceOf(MetricDimension.class, parsed.groupBy().get(0)).grain());
        MetricBinding binding = assertInstanceOf(MetricBinding.class, parsed.groupBy().get(1));
        assertEquals("user__province", binding.bindings().get("sales_amount").dimension());
        assertEquals(query.at("/filters/0/value"), parsed.filters().get(0).value());
        assertEquals("metric_time__day", parsed.orderBy().get(0).fieldId());
        assertEquals(Set.of("extension"), parsed.extensions().keySet());

        metrics.call(query.toString(), context);
        JsonNode body = posted.get();
        assertEquals("QUERY", body.path("mode").asString());
        assertEquals(1000, body.path("limit").asInt());
        assertFalse(body.has("environmentId") || body.has("expectedBuildId"));
        assertTrue(body.path("extension").isNull());
        assertEquals("9bcd4d2095b962dca7782b906b9a9ba128b553f796bdf96a1709926bc6aec972", body.at("/groupBy/0/optionId").asString());
        assertEquals(body.at("/groupBy/0/optionId"), body.at("/orderBy/0/fieldId"));
        assertEquals("eef2a49b1a2f83c537245349e119b720db9514177008313e620c017145e34534",
                body.at("/groupBy/1/bindings/sales_amount/optionId").asString());
        assertEquals(query.at("/filters/0/value"), body.at("/filters/0/value"));
        assertTrue(body.at("/filters/0/optionId").isString());
        assertFalse(body.at("/filters/0").has("dimension"));

        ObjectNode filter = (ObjectNode) query.at("/filters/0");
        filter.putObject("value").put("custom", 1);
        filter.put("extra", "keep");
        ToolExecutionException failure = assertThrows(ToolExecutionException.class, () -> metrics.call(query.toString(), context));
        assertTrue(failure.getMessage().contains("HTTP 400"));
        assertEquals(filter.path("value"), posted.get().at("/filters/0/value"));
        assertEquals("keep", posted.get().at("/filters/0/extra").asString());
    }

    @Test
    void validatesDeploymentBeforeMetricLimitAndAfterQuery() {
        ObjectNode query = JSON.createObjectNode().put("environmentId", ENV)
                .put("expectedBuildId", ENV).put("limit", 100001);
        query.putArray("metrics").add("amount");
        ToolExecutionException changed = assertThrows(ToolExecutionException.class, () -> metrics.call(query.toString(), context));
        assertTrue(changed.getMessage().contains("DEPLOYMENT_CHANGED"));
        query.put("expectedBuildId", BUILD);
        assertTrue(assertThrows(ToolExecutionException.class, () -> metrics.call(query.toString(), context))
                .getMessage().contains("100000"));
        query.putNull("limit");
        assertThrows(ToolExecutionException.class, () -> metrics.call(query.toString(), context));
        assertNull(posted.get());
        query.put("limit", 100000);
        active.set(ENV);
        assertTrue(assertThrows(ToolExecutionException.class, () -> metrics.call(query.toString(), context))
                .getMessage().contains("DEPLOYMENT_CHANGED"));
        assertEquals(100000, posted.get().path("limit").asInt());
        assertTrue(assertThrows(ToolExecutionException.class, () -> sql.call("{")).getMessage().contains("已登录"));
        assertTrue(assertThrows(ToolExecutionException.class, () -> metrics.call("[]", context)).getMessage().contains("JSON 对象"));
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
