package com.dataagent.tool.export;

import com.dataagent.model.export.CreateExportJobRequest;
import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.agent.AgentRunContext;
import com.dataagent.model.export.ExportFetchMode;
import com.dataagent.model.export.ExportSourceType;
import com.dataagent.tool.git.GiteaClient;
import com.dataagent.tool.metric.DeployedQueryClient;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExportExcelToolTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @Test
    void validatesBuildAndCreatesPendingExportJob() throws Exception {
        UUID envId = UUID.randomUUID();
        UUID buildId = UUID.randomUUID();
        UUID expectedJobId = UUID.randomUUID();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/assets", exchange -> {
            String json = "[{\"kind\":\"DATASET\",\"buildId\":\"" + buildId + "\","
                    + "\"target\":{\"environmentId\":\"" + envId + "\",\"repository\":\"http://gitea.local/org/repo.git\"}}]";
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            AtomicReference<CreateExportJobRequest> captured = new AtomicReference<>();
            ExportJobCreator creator = request -> {
                captured.set(request);
                return expectedJobId;
            };
            ExportExcelTool tool = new ExportExcelTool(
                    new DeployedQueryClient(baseUrl),
                    userId -> "platform-token",
                    new GiteaClient("http://gitea.local/api/v1"),
                    creator);

            UUID userId = UUID.randomUUID();
            AccountToolContext account = new AccountToolContext(userId, "org/repo", "gitea-token", 1L, null);
            ToolContext context = new ToolContext(Map.of(
                    AccountToolContext.TOOL_CONTEXT_KEY, account,
                    AgentRunContext.SESSION_ID, "session-42"));

            String input = "{\"environmentId\":\"" + envId + "\","
                    + "\"expectedBuildId\":\"" + buildId + "\","
                    + "\"sourceType\":\"SQL\","
                    + "\"sql\":\"SELECT id, gmv FROM orders\","
                    + "\"fileName\":\"销售明细(2026Q4).xlsx\","
                    + "\"formatScript\":\"from agent_excel_sdk import ExportPipeline\\nExportPipeline('/work/input','/work/output','销售明细(2026Q4).xlsx').run()\"}";

            String output = tool.call(input, context);
            JsonNode receipt = JSON_MAPPER.readTree(output);
            assertEquals(expectedJobId.toString(), receipt.path("jobId").asString());
            assertEquals("PENDING", receipt.path("status").asString());
            assertEquals("销售明细(2026Q4).xlsx", receipt.path("fileName").asString());

            assertNotNull(captured.get());
            assertEquals(userId, captured.get().userId());
            assertEquals("session-42", captured.get().sessionId());
            assertEquals(ExportSourceType.SQL, captured.get().sourceType());
            assertEquals(ExportFetchMode.SINGLE, captured.get().fetchMode());
            assertEquals(buildId, captured.get().buildId());

            String description = tool.getToolDefinition().description();
            assertTrue(description.contains("ExportPipeline"));
            assertTrue(description.contains("business_blue"));
            assertTrue(description.contains("/work/input"));
        } finally {
            server.stop(0);
        }
    }
}
