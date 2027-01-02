package com.dataagent.tool.metric;

import com.dataagent.model.account.AccountToolContext;
import com.dataagent.tool.git.helpers.GiteaClient;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.execution.ToolExecutionException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QueryToolModeContractTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @Test
    void schemasExposePreviewAnd100kLimit() throws Exception {
        QuerySqlTool sqlTool = new QuerySqlTool("http://127.0.0.1:1", userId -> "token",
                new GiteaClient("http://127.0.0.1:1/api/v1"));
        JsonNode sqlSchema = JSON_MAPPER.readTree(sqlTool.getToolDefinition().inputSchema());
        assertEquals("PREVIEW", sqlSchema.at("/properties/mode/default").asString());
        assertEquals(100000, sqlSchema.at("/properties/limit/maximum").asInt());
        Set<String> sqlModes = new HashSet<>();
        sqlSchema.at("/properties/mode/enum").forEach(node -> sqlModes.add(node.asString()));
        assertEquals(Set.of("PREVIEW"), sqlModes);

        QueryMetricsTool metricsTool = new QueryMetricsTool("http://127.0.0.1:1", userId -> "token");
        JsonNode metricsSchema = JSON_MAPPER.readTree(metricsTool.getToolDefinition().inputSchema());
        assertEquals(2, metricsSchema.at("/properties/groupBy/items/oneOf").size());
        assertEquals(100000, metricsSchema.at("/properties/limit/maximum").asInt());
        Set<String> metricModes = new HashSet<>();
        metricsSchema.at("/properties/mode/enum").forEach(node -> metricModes.add(node.asString()));
        assertEquals(Set.of("QUERY", "EXPLAIN"), metricModes);
    }

    @Test
    void querySchemasDescribeNestedConstraintsAndNumericDefaults() throws Exception {
        String url = "http://127.0.0.1:1";
        QuerySqlTool sql = new QuerySqlTool(url, id -> "token", new GiteaClient(url + "/api/v1"));
        QueryMetricsTool metrics = new QueryMetricsTool(url, id -> "token");
        JsonNode sqlFields = JSON_MAPPER.readTree(sql.getToolDefinition().inputSchema()).path("properties");
        JsonNode fields = JSON_MAPPER.readTree(metrics.getToolDefinition().inputSchema()).path("properties");
        for (JsonNode properties : new JsonNode[]{sqlFields, fields}) {
            assertEquals("uuid", properties.at("/environmentId/format").asString());
            assertEquals("uuid", properties.at("/expectedBuildId/format").asString());
            assertEquals(1, properties.at("/limit/minimum").asInt());
            assertEquals(1000, properties.at("/limit/default").intValue());
        }
        assertEquals(65536, sqlFields.at("/sql/maxLength").asInt());
        assertTrue("\nSELECT name, amount\nFROM orders\n".matches(sqlFields.at("/sql/pattern").asString()));
        assertEquals("QUERY", fields.at("/mode/default").asString());
        assertEquals("date-time", fields.at("/startTime/format").asString());
        assertEquals("date-time", fields.at("/endTime/format").asString());
        for (String field : new String[]{"metrics", "groupBy", "filters", "orderBy"}) {
            assertEquals(100, fields.path(field).path("maxItems").asInt());
        }
        assertEquals(1, fields.at("/metrics/minItems").asInt());
        assertTrue("sales_amount".matches(fields.at("/metrics/items/pattern").asString()));
        JsonNode groups = fields.at("/groupBy/items/oneOf");
        assertEquals("dimension", groups.at("/0/required/0").asString());
        assertTrue("metric_time__day".matches(groups.at("/0/properties/dimension/pattern").asString()));
        assertTrue("month".matches(groups.at("/0/properties/grain/pattern").asString()));
        JsonNode bindings = groups.at("/1/properties/bindings");
        assertEquals(1, bindings.path("minProperties").asInt());
        assertEquals(groups.get(0), bindings.path("additionalProperties"));
        JsonNode filter = fields.at("/filters/items");
        assertTrue("order_item__sales_channel".matches(filter.at("/properties/dimension/pattern").asString()));
        assertEquals("IN", filter.at("/if/properties/operator/const").asString());
        JsonNode values = filter.at("/then/properties/value");
        assertEquals("array", values.path("type").asString());
        assertEquals(1, values.path("minItems").asInt());
        assertEquals(100, values.path("maxItems").asInt());
        assertEquals(JSON_MAPPER.readTree("[\"string\",\"number\",\"boolean\"]"), values.at("/items/type"));
        assertEquals(values.at("/items/type"), filter.at("/else/properties/value/type"));
        assertTrue(filter.at("/properties/value/description").asString().contains("IN"));
        assertTrue("sales_amount".matches(fields.at("/orderBy/items/properties/fieldId/pattern").asString()));
        assertEquals(JSON_MAPPER.readTree("[\"ASC\",\"DESC\"]"), fields.at("/orderBy/items/properties/direction/enum"));
    }

    @Test
    void querySqlRejectsLargeLimitAndRetiredFullQueryMode() throws Exception {
        QuerySqlTool sqlTool = new QuerySqlTool("http://127.0.0.1:1", userId -> "token",
                new GiteaClient("http://127.0.0.1:1/api/v1"));
        AccountToolContext account = new AccountToolContext(UUID.randomUUID(), "org/repo", "gitea-token", 1L, null);
        ToolContext context = new ToolContext(Map.of(AccountToolContext.TOOL_CONTEXT_KEY, account));
        String envId = UUID.randomUUID().toString();

        ToolExecutionException limitFailure = assertThrows(ToolExecutionException.class, () -> sqlTool.call(
                "{\"environmentId\":\"" + envId + "\",\"sql\":\"SELECT 1\",\"mode\":\"PREVIEW\",\"limit\":100001}",
                context));
        assertTrue(limitFailure.getMessage().contains("100000"));

        ToolExecutionException fullQueryFailure = assertThrows(ToolExecutionException.class, () -> sqlTool.call(
                "{\"environmentId\":\"" + envId + "\",\"sql\":\"SELECT 1\",\"mode\":\"FULL_QUERY\"}",
                context));
        assertTrue(fullQueryFailure.getMessage().contains("PREVIEW"));
    }
}
