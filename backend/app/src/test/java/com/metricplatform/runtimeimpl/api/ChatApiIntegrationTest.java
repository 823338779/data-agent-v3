package com.metricplatform.runtimeimpl.api;

import com.metricplatform.runtimeimpl.PostgresSupport;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.BufferedReader;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 仅在测试中启动协议替身，实际经过 Spring AI OpenAI 适配器、HTTP API 和真实工具。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ChatApiIntegrationTest extends PostgresSupport {

    /** 本地模型替身接收 Responses 请求的路径。 */
    private static final String RESPONSES_PATH = "/v1/responses";

    /** 关联模型工具请求和下一轮工具回执的 ID。 */
    private static final String CALL_ID = "calculate-1";

    /** 由模型替身分块返回的加法参数。 */
    private static final String ARGUMENTS = "{\"operation\":\"ADD\",\"left\":5,\"right\":7}";

    /** 读取模型请求并编码 Responses 事件。 */
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** 按到达顺序捕获的上游请求，用于核对历史和工具回执。 */
    private static final List<JsonNode> REQUESTS = new CopyOnWriteArrayList<>();

    /** 模拟模型提供方的本地 HTTP 服务。 */
    private static final HttpServer PROVIDER = startProvider();

    /** 暂停上游完成事件，让客户端验证先收到正文增量。 */
    private static CountDownLatch upstreamGate = new CountDownLatch(1);

    /** 记录上游是否已发送完成事件。 */
    private static final AtomicBoolean UPSTREAM_FINISHED = new AtomicBoolean();

    /** 通过真实 HTTP 连接读取聊天端点的 SSE。 */
    private final HttpClient client = HttpClient.newHttpClient();

    /** 用于模拟终态提交失败并核对数据库内容。 */
    @Autowired
    private JdbcTemplate jdbc;

    /** 本次测试应用监听的 HTTP 端口。 */
    @LocalServerPort
    private int port;

    @DynamicPropertySource
    static void modelProperties(DynamicPropertyRegistry registry) {
        registry.add("app.chat.base-url", () -> "http://127.0.0.1:" + PROVIDER.getAddress().getPort() + "/v1");
        registry.add("app.chat.api-key", () -> "test-only-secret-key");
        registry.add("app.chat.model", () -> "test-model");
    }

    @BeforeEach
    void clearRequests() {
        REQUESTS.clear();
        upstreamGate = new CountDownLatch(1);
        UPSTREAM_FINISHED.set(false);
    }

    @AfterAll
    static void closeProvider() {
        PROVIDER.stop(0);
    }

    @Test
    void historyApiReturnsSavedToolResult() throws Exception {
        assertThat(post("/api/chat/stream", "persist-tools", "计算 5 + 7").body())
                .contains("event:COMPLETED");
        var history = this.client.send(HttpRequest.newBuilder(uri("/api/conversations/persist-tools"))
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(history.statusCode()).isEqualTo(200);
        assertThat(history.body()).contains("计算 5 + 7", "我先计算", "计算结果是 12", "\"result\":\"12\"");
    }

    @Test
    void failedTerminalCommitDoesNotPublishSuccessAndRetainsVisiblePartialText() throws Exception {
        jdbc.execute("""
                ALTER TABLE chat_run ADD CONSTRAINT reject_fixture_success
                CHECK (session_id <> 'db-failure-fixture' OR status <> 'COMPLETED') NOT VALID
                """);
        try {
            var response = post("/api/chat/stream", "db-failure-fixture", "测试最终提交失败");
            assertThat(response.body()).contains("event:TEXT_DELTA", "event:ERROR")
                    .doesNotContain("event:COMPLETED", "reject_fixture_success");
            var history = this.client.send(HttpRequest.newBuilder(uri("/api/conversations/db-failure-fixture"))
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertThat(history.body()).contains("\"state\":\"failed\"", "已收到你的消息。");
            assertThat(jdbc.queryForObject("""
                    SELECT count(*) FROM chat_message m JOIN chat_run r ON m.run_id=r.run_id
                    WHERE r.session_id='db-failure-fixture' AND m.role='assistant' AND m.partial
                    """, Integer.class)).isEqualTo(1);
        } finally {
            jdbc.execute("ALTER TABLE chat_run DROP CONSTRAINT reject_fixture_success");
        }
    }

    @Test
    void legacyNonStreamingEndpointIsNotAvailable() throws Exception {
        HttpResponse<String> response = post("/api/chat", "legacy", "旧接口");
        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(REQUESTS).isEmpty();
    }

    @Test
    void streamingChatUsesTheConfiguredModelAndMaintainsConversationHistory() throws Exception {
        HttpResponse<String> first = post("/api/chat/stream", "memory-session", "记住名字张三");
        HttpResponse<String> second = post("/api/chat/stream", "memory-session", "我叫什么名字？");

        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(second.statusCode()).isEqualTo(200);
        assertThat(second.body()).contains("event:COMPLETED", "\"text\":\"已收到你的消息。\"");
        assertThat(REQUESTS.get(REQUESTS.size() - 1).get("input").toString()).contains("记住名字张三");

        HttpResponse<String> deletion = this.client.send(HttpRequest.newBuilder(uri("/api/conversations/memory-session"))
                .DELETE().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(deletion.statusCode()).isEqualTo(204);
        post("/api/chat/stream", "memory-session", "新问题");
        assertThat(REQUESTS.get(REQUESTS.size() - 1).get("input").toString()).doesNotContain("记住名字张三");
    }

    @Test
    void streamingChatAggregatesProviderToolArgumentsAndPublishesActualToolResults() throws Exception {
        HttpResponse<String> response = post("/api/chat/stream", "tool-session", "计算 5 + 7");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("content-type").orElse("")).contains("text/event-stream");
        assertThat(response.body()).contains("event:TEXT_DELTA", "event:TOOL_STARTED", "event:TOOL_COMPLETED",
                "event:COMPLETED", "\"result\":\"12\"", "\"text\":\"计算结果是 12。\"");
        assertThat(response.body()).doesNotContain("event:ERROR", "test-only-secret-key");
        assertThat(response.body().indexOf("event:TOOL_COMPLETED"))
                .isLessThan(response.body().lastIndexOf("event:TEXT_DELTA"));
        assertThat(REQUESTS).hasSize(2);
        // Responses 必须回传同一个 call_id，不能把结果装进 Chat Completions 的 role=tool 消息。
        JsonNode input = REQUESTS.get(1).get("input");
        JsonNode result = input.get(input.size() - 1);
        assertThat(result.path("type").asString()).isEqualTo("function_call_output");
        assertThat(result.path("call_id").asString()).isEqualTo(CALL_ID);
        assertThat(result.path("output").asString()).isEqualTo("12");
        assertThat(input.toString()).contains("function_call", CALL_ID);
        JsonNode modelTools = REQUESTS.get(0).path("tools");
        assertThat(modelTools.get(0).path("type").asString()).isEqualTo("function");
        var config = this.client.send(HttpRequest.newBuilder(uri("/api/config")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        JsonNode displayedTools = JSON.readTree(config.body()).get("tools");
        assertThat(displayedTools.size()).isEqualTo(modelTools.size());
        for (int index = 0; index < modelTools.size(); index++) {
            assertThat(displayedTools.get(index).get("name")).isEqualTo(modelTools.get(index).get("name"));
            assertThat(displayedTools.get(index).get("description")).isEqualTo(modelTools.get(index).get("description"));
        }
        assertThat(REQUESTS).allSatisfy(body -> {
            assertThat(body.has("messages")).isFalse();
            assertThat(body.path("store").asBoolean(true)).isFalse();
        });
        assertThat(response.body().indexOf("我先计算")).isLessThan(response.body().indexOf("event:TOOL_STARTED"));
        assertThat(response.body().split("\\R\\R")).filteredOn(event -> event.startsWith("event:TEXT_DELTA")
                && event.contains("我先计算")).hasSize(1);
    }

    @Test
    void providerErrorsAreSanitizedForStreamingClients() throws Exception {
        HttpResponse<String> streaming = post("/api/chat/stream", "error-stream", "provider-error");

        assertThat(streaming.statusCode()).isEqualTo(200);
        assertThat(streaming.body()).contains("event:ERROR").doesNotContain("SECRET-provider-body", "event:COMPLETED");
        assertThat(REQUESTS).hasSize(1);
        assertThat(REQUESTS.get(0).toString()).contains("provider-error");
    }

    @Test
    void actualHttpClientReceivesTextWhileTheProviderIsStillPaused() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(uri("/api/chat/stream"))
                .header("Content-Type", "application/json").header("Accept", "text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(
                        Map.of("sessionId", "incremental", "message", "incremental-gate")))).build();
        try {
            HttpResponse<InputStream> response = this.client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            assertThat(response.statusCode()).isEqualTo(200);
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
                boolean deltaReceived = false;
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.equals("event:TEXT_DELTA")) {
                        deltaReceived = true;
                        break;
                    }
                }
                assertThat(deltaReceived).isTrue();
                assertThat(UPSTREAM_FINISHED.get()).as("必须在上游完成前收到文本，不能等整个循环结束才刷出").isFalse();
                upstreamGate.countDown();
                assertThat(reader.lines().anyMatch(value -> value.equals("event:COMPLETED"))).isTrue();
            }
        } finally {
            upstreamGate.countDown();
        }
    }

    private HttpResponse<String> post(String path, String sessionId, String message) throws Exception {
        return this.client.send(HttpRequest.newBuilder(uri(path)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(
                        Map.of("sessionId", sessionId, "message", message)))).build(), HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + this.port + path);
    }

    private static HttpServer startProvider() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext(RESPONSES_PATH, ChatApiIntegrationTest::respond);
            server.start();
            return server;
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    private static void respond(HttpExchange exchange) throws IOException {
        try (exchange) {
            JsonNode request = JSON.readTree(exchange.getRequestBody().readAllBytes());
            REQUESTS.add(request);
            // 旧的非流式请求不能再通过此替身，以免 SSE 对话悄悄降级。
            if (!request.path("stream").asBoolean(false)) {
                exchange.sendResponseHeaders(400, -1);
                return;
            }
            if (request.toString().contains("provider-error")) {
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                byte[] error = JSON.writeValueAsBytes(Map.of("error", Map.of("message", "SECRET-provider-body",
                        "type", "invalid_request_error", "code", "invalid_api_key")));
                exchange.sendResponseHeaders(401, error.length);
                exchange.getResponseBody().write(error);
                return;
            }
            // Responses 流逐步发送正文和工具参数，最终事件包含完整条目。
            JsonNode input = request.get("input");
            boolean toolResult = "function_call_output".equals(input.get(input.size() - 1).path("type").asString());
            boolean calculation = request.toString().contains("计算 5 + 7");
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            OutputStream output = exchange.getResponseBody();
            List<Map<String, Object>> items;
            event(output, "response.created", 0, Map.of("response", response("in_progress", List.of())));
            if (request.toString().contains("incremental-gate")) {
                delta(output, "第一段", 1);
                try {
                    upstreamGate.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new IOException(exception);
                }
                UPSTREAM_FINISHED.set(true);
                delta(output, "后续内容", 2);
                items = List.of(message("第一段后续内容"));
                itemEvent(output, "response.output_item.done", 3, 0, items.get(0));
            } else if (calculation && !toolResult) {
                delta(output, "我先计算", 1);
                Map<String, Object> text = message("我先计算");
                itemEvent(output, "response.output_item.done", 2, 0, text);
                itemEvent(output, "response.output_item.added", 3, 1, call("", "in_progress"));
                event(output, "response.function_call_arguments.delta", 4, Map.of("output_index", 1,
                        "item_id", "fc_test", "delta", ARGUMENTS.substring(0, 18)));
                event(output, "response.function_call_arguments.delta", 5, Map.of("output_index", 1,
                        "item_id", "fc_test", "delta", ARGUMENTS.substring(18)));
                Map<String, Object> complete = call(ARGUMENTS, "completed");
                itemEvent(output, "response.output_item.done", 6, 1, complete);
                items = List.of(text, complete);
            } else if (calculation) {
                delta(output, "计算结果是 ", 1);
                delta(output, "12。", 2);
                items = List.of(message("计算结果是 12。"));
                itemEvent(output, "response.output_item.done", 3, 0, items.get(0));
            } else {
                String answer = "已收到你的消息。";
                delta(output, answer, 1);
                items = List.of(message(answer));
                itemEvent(output, "response.output_item.done", 2, 0, items.get(0));
            }
            event(output, "response.completed", 7, Map.of("response", response("completed", items)));
        }
    }

    // 生成可被 SDK 解析的最小 Responses 响应，避免把 Chat Completions 的 choices 混进替身。
    private static Map<String, Object> response(String status, List<Map<String, Object>> items) {
        return Map.ofEntries(Map.entry("id", "resp_test"), Map.entry("object", "response"),
                Map.entry("created_at", 1), Map.entry("status", status), Map.entry("model", "test-model"),
                Map.entry("output", items), Map.entry("parallel_tool_calls", false),
                Map.entry("tool_choice", "auto"), Map.entry("tools", List.of()));
    }

    private static Map<String, Object> message(String text) {
        return Map.of("type", "message", "id", "msg_test", "role", "assistant", "status", "completed",
                "content", List.of(Map.of("type", "output_text", "text", text, "annotations", List.of())));
    }

    private static Map<String, Object> call(String arguments, String status) {
        return Map.of("type", "function_call", "id", "fc_test", "call_id", CALL_ID,
                "name", "calculate", "arguments", arguments, "status", status);
    }

    private static void delta(OutputStream output, String text, int sequence) throws IOException {
        event(output, "response.output_text.delta", sequence,
                Map.of("item_id", "msg_test", "output_index", 0, "content_index", 0, "delta", text));
    }

    private static void itemEvent(OutputStream output, String type, int sequence, int index, Map<String, Object> item)
            throws IOException {
        event(output, type, sequence, Map.of("output_index", index, "item", item));
    }

    private static void event(OutputStream output, String type, int sequence, Map<String, Object> payload)
            throws IOException {
        Map<String, Object> event = new LinkedHashMap<>(payload);
        event.put("type", type);
        event.put("sequence_number", sequence);
        output.write(("event: " + type + "\ndata: " + JSON.writeValueAsString(event) + "\n\n")
                .getBytes(StandardCharsets.UTF_8));
        output.flush();
    }
}
