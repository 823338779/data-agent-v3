package com.metricplatform.runtimeimpl.api;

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

import org.springframework.boot.test.context.SpringBootTest;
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
class ChatApiIntegrationTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final List<JsonNode> REQUESTS = new CopyOnWriteArrayList<>();

    private static final HttpServer PROVIDER = startProvider();

    private static CountDownLatch upstreamGate = new CountDownLatch(1);

    private static final AtomicBoolean UPSTREAM_FINISHED = new AtomicBoolean();

    private final HttpClient client = HttpClient.newHttpClient();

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
    void synchronousChatUsesTheConfiguredModelAndMaintainsConversationHistory() throws Exception {
        HttpResponse<String> first = post("/api/chat", "memory-thread", "记住名字张三");
        HttpResponse<String> second = post("/api/chat", "memory-thread", "我叫什么名字？");

        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(second.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(second.body()).get("answer").asString()).isEqualTo("已收到你的消息。");
        assertThat(REQUESTS.get(REQUESTS.size() - 1).get("messages").toString()).contains("记住名字张三");

        HttpResponse<String> deletion = this.client.send(HttpRequest.newBuilder(uri("/api/conversations/memory-thread"))
                .DELETE().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(deletion.statusCode()).isEqualTo(204);
        post("/api/chat", "memory-thread", "新问题");
        assertThat(REQUESTS.get(REQUESTS.size() - 1).get("messages").toString()).doesNotContain("记住名字张三");
    }

    @Test
    void streamingChatAggregatesProviderToolArgumentsAndPublishesActualToolResults() throws Exception {
        HttpResponse<String> response = post("/api/chat/stream", "tool-thread", "计算 5 + 7");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("content-type").orElse("")).contains("text/event-stream");
        assertThat(response.body()).contains("event:TEXT_DELTA", "event:TOOL_STARTED", "event:TOOL_COMPLETED",
                "event:COMPLETED", "\"result\":\"12\"", "\"text\":\"计算结果是 12。\"");
        assertThat(response.body()).doesNotContain("event:ERROR", "test-only-secret-key");
        assertThat(response.body().indexOf("event:TOOL_COMPLETED"))
                .isLessThan(response.body().lastIndexOf("event:TEXT_DELTA"));
        assertThat(REQUESTS).hasSize(2);
        JsonNode secondMessages = REQUESTS.get(1).get("messages");
        assertThat(secondMessages.get(secondMessages.size() - 1).get("role").asString()).isEqualTo("tool");
        assertThat(secondMessages.get(secondMessages.size() - 1).get("content").asString()).isEqualTo("12");
    }

    @Test
    void providerErrorsAreSanitizedForBothJsonAndStreamingClients() throws Exception {
        HttpResponse<String> synchronous = post("/api/chat", "error-sync", "provider-error");
        HttpResponse<String> streaming = post("/api/chat/stream", "error-stream", "provider-error");

        assertThat(synchronous.statusCode()).isEqualTo(502);
        assertThat(synchronous.body()).contains("MODEL_REQUEST_FAILED").doesNotContain("SECRET-provider-body");
        assertThat(streaming.statusCode()).isEqualTo(200);
        assertThat(streaming.body()).contains("event:ERROR").doesNotContain("SECRET-provider-body", "event:COMPLETED");
        assertThat(REQUESTS).hasSize(2);
        assertThat(REQUESTS).allMatch(request -> request.toString().contains("provider-error"));
    }

    @Test
    void actualHttpClientReceivesTextWhileTheProviderIsStillPaused() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(uri("/api/chat/stream"))
                .header("Content-Type", "application/json").header("Accept", "text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(
                        Map.of("threadId", "incremental", "message", "incremental-gate")))).build();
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

    private HttpResponse<String> post(String path, String threadId, String message) throws Exception {
        return this.client.send(HttpRequest.newBuilder(uri(path)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(
                        Map.of("threadId", threadId, "message", message)))).build(), HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + this.port + path);
    }

    private static HttpServer startProvider() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/v1/chat/completions", ChatApiIntegrationTest::respond);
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
            if (request.toString().contains("provider-error")) {
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                byte[] error = JSON.writeValueAsBytes(Map.of("error", Map.of("message", "SECRET-provider-body",
                        "type", "invalid_request_error", "code", "invalid_api_key")));
                exchange.sendResponseHeaders(401, error.length);
                exchange.getResponseBody().write(error);
                return;
            }
            JsonNode messages = request.get("messages");
            boolean toolResult = "tool".equals(messages.get(messages.size() - 1).get("role").asString());
            boolean calculation = request.toString().contains("计算 5 + 7");
            if (request.path("stream").asBoolean(false)) {
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                OutputStream output = exchange.getResponseBody();
                if (request.toString().contains("incremental-gate")) {
                    writeChunk(output, Map.of("role", "assistant", "content", "第一段"), null);
                    try {
                        upstreamGate.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        throw new IOException(exception);
                    }
                    UPSTREAM_FINISHED.set(true);
                    writeChunk(output, Map.of("content", "后续内容"), null);
                    writeChunk(output, Map.of(), "stop");
                } else if (calculation && !toolResult) {
                    writeChunk(output, Map.of("role", "assistant", "tool_calls", List.of(Map.of("index", 0,
                            "id", "calculate-1", "type", "function", "function", Map.of("name", "calculate",
                                    "arguments", "{\"operation\":\"ADD\",")))), null);
                    writeChunk(output, Map.of("tool_calls", List.of(Map.of("index", 0, "function",
                            Map.of("arguments", "\"left\":5,\"right\":7}")))), null);
                    writeChunk(output, Map.of(), "tool_calls");
                } else {
                    writeChunk(output, Map.of("role", "assistant", "content", "计算结果是 "), null);
                    writeChunk(output, Map.of("content", "12。"), null);
                    writeChunk(output, Map.of(), "stop");
                }
                output.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                output.flush();
            } else {
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                byte[] answer = JSON.writeValueAsBytes(Map.of("id", "test-answer", "object", "chat.completion",
                        "created", 1, "model", "test-model", "choices", List.of(Map.of("index", 0,
                                "message", Map.of("role", "assistant", "content", "已收到你的消息。"),
                                "finish_reason", "stop"))));
                exchange.sendResponseHeaders(200, answer.length);
                exchange.getResponseBody().write(answer);
            }
        }
    }

    private static void writeChunk(OutputStream output, Map<String, Object> delta, String finishReason)
            throws IOException {
        Map<String, Object> choice = new LinkedHashMap<>();
        choice.put("index", 0);
        choice.put("delta", delta);
        choice.put("finish_reason", finishReason);
        String chunk = JSON.writeValueAsString(Map.of("id", "stream-test", "object", "chat.completion.chunk",
                "created", 1, "model", "test-model", "choices", List.of(choice)));
        output.write(("data: " + chunk + "\n\n").getBytes(StandardCharsets.UTF_8));
        output.flush();
    }
}
