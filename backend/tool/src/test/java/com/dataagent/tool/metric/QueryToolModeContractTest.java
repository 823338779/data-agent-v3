package com.dataagent.tool.metric;

import com.dataagent.model.account.AccountToolContext;
import com.dataagent.tool.git.GiteaClient;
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
