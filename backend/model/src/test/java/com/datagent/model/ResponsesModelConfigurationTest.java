package com.datagent.model;

import static org.assertj.core.api.Assertions.*;

import com.openai.client.OpenAIClient;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.MessageAggregator;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.responses.OpenAiResponsesChatModel;
import org.springframework.ai.openai.responses.OpenAiResponsesChatOptions;
import org.springframework.ai.openai.responses.OpenAiResponsesMetadata;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class ResponsesModelConfigurationTest {
    private static final JsonMapper JSON = new JsonMapper();
    private static final String ROUTE = "/gateway/llm/responses";
    private static final Prompt PROMPT = new Prompt(List.of(new SystemMessage("system"), new UserMessage("hi")),
            OpenAiResponsesChatOptions.builder().model("test-model").maxOutputTokens(100).build());
    private final AtomicReference<JsonNode> sent = new AtomicReference<>();
    private final AtomicReference<String> authorization = new AtomicReference<>();
    private final AtomicReference<URI> requestUri = new AtomicReference<>();
    private HttpServer server;
    private OpenAIClient client;

    @AfterEach void stop() {
        if (client != null) client.close();
        if (server != null) server.stop(0);
    }

    private OpenAiResponsesChatModel endpoint(String token, Duration timeout, HttpHandler handler)
            throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(ROUTE, exchange -> {
            try (exchange) {
                sent.set(JSON.readTree(exchange.getRequestBody()));
                authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                requestUri.set(exchange.getRequestURI());
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                handler.handle(exchange);
            }
        });
        server.start();
        var config = new ResponsesModelConfiguration();
        var address = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + ROUTE + "?profile=test");
        client = config.openAiClient(address, token, timeout);
        return config.responsesChatModel(client);
    }

    private static String event(String type, Map<String, Object> fields) {
        var data = new LinkedHashMap<>(fields);
        data.put("sequence_number", 1);
        data.put("type", type);
        return "event: " + type + "\ndata: " + JSON.writeValueAsString(data) + "\n\n";
    }

    private static String terminal(String status, Map<String, Object> fields) {
        var response = new LinkedHashMap<>(fields);
        response.put("id", "resp_test");
        response.put("model", "test-model");
        response.put("created_at", 1);
        response.put("status", status);
        response.putIfAbsent("output", List.of());
        return event("response." + status, Map.of("response", response));
    }

    private static Map<String, Object> call(String id, String name) {
        return Map.of("type", "function_call", "id", "fc_" + id, "call_id", id, "name", name, "arguments", "{}");
    }

    private static void write(HttpExchange exchange, String body) throws IOException {
        exchange.getResponseBody().write(body.getBytes(StandardCharsets.UTF_8));
        exchange.getResponseBody().flush();
    }

    @Test void streamsTextAndReplaysNativeReasoningAndToolParts() throws Exception {
        var reasoning = Map.of("id", "rs_1", "type", "reasoning", "encrypted_content", "opaque",
                "summary", List.of(Map.of("type", "summary_text", "text", "摘要")));
        var message = Map.of("type", "message", "id", "msg_test", "status", "completed", "role", "assistant",
                "content", List.of(Map.of("type", "output_text", "text", "你好", "annotations", List.of())));
        String stream = event("response.created", Map.of("response", Map.of("id", "resp_test", "model", "test-model",
                        "created_at", 1, "status", "in_progress", "output", List.of())))
                + event("response.output_text.delta", Map.of("delta", "你", "output_index", 1))
                + event("response.reasoning_summary_text.delta", Map.of("delta", "摘要", "output_index", 0))
                + event("response.output_text.delta", Map.of("delta", "好", "output_index", 1))
                + terminal("completed", Map.of("output", List.of(reasoning, message, call("a", "first"), call("b", "second"))));
        var model = endpoint("test-token", Duration.ofSeconds(3), exchange -> write(exchange, stream));
        var chunks = new ArrayList<String>();
        var result = new AtomicReference<ChatResponse>();
        new MessageAggregator().aggregate(model.stream(PROMPT).doOnNext(chunk -> {
            String text = chunk.getResult().getOutput().getText();
            if (text != null && !text.isEmpty()) chunks.add(text);
        }), result::set).blockLast();

        assertThat(authorization.get()).isEqualTo("Bearer test-token");
        assertThat(requestUri.get().toString()).isEqualTo(ROUTE + "?profile=test");
        assertThat(chunks).containsExactly("你", "好");
        var answer = result.get().getResult().getOutput();
        assertThat(answer.getText()).isEqualTo("你好");
        assertThat(answer.getToolCalls()).extracting(AssistantMessage.ToolCall::id).containsExactly("a", "b");
        JsonNode request = sent.get();
        assertThat(request.path("instructions").asString()).isEqualTo("system");
        assertThat(request.path("model").asString()).isEqualTo("test-model");
        assertThat(request.path("stream").booleanValue()).isTrue();
        assertThat(request.path("store").booleanValue()).isFalse();
        assertThat(request.path("max_output_tokens").asInt()).isEqualTo(100);
        assertThat(request.path("include")).isEqualTo(JSON.valueToTree(List.of("reasoning.encrypted_content")));

        var receipts = ToolResponseMessage.builder().responses(List.of(
                new ToolResponseMessage.ToolResponse("a", "first", "ok"),
                new ToolResponseMessage.ToolResponse("b", "second", "other"))).build();
        model.stream(new Prompt(List.of(new UserMessage("hi"), answer, receipts), PROMPT.getOptions())).blockLast();
        var input = sent.get().path("input");
        assertThat(input.get(1)).isEqualTo(JSON.valueToTree(reasoning));
        assertThat(input.get(3).path("call_id").asString()).isEqualTo("a");
        assertThat(input.get(4).path("call_id").asString()).isEqualTo("b");
        assertThat(input.get(6)).isEqualTo(JSON.valueToTree(Map.of("type", "function_call_output",
                "call_id", "b", "output", "other")));
        assertThat(sent.get().has("previous_response_id")).isFalse();
    }

    @Test void exposesTruncationAndUsageTogether() throws Exception {
        String stream = terminal("incomplete", Map.of("incomplete_details", Map.of("reason", "max_output_tokens"),
                "usage", Map.of("input_tokens", 37, "output_tokens", 0, "total_tokens", 37)));
        var model = endpoint("", Duration.ofSeconds(3), exchange -> write(exchange, stream));
        var metadata = model.stream(PROMPT).blockLast().getMetadata();
        assertThat(authorization.get()).isNull();
        assertThat(metadata.<String>get(OpenAiResponsesMetadata.STATUS)).isEqualTo("incomplete");
        assertThat(metadata.<String>get(OpenAiResponsesMetadata.INCOMPLETE_REASON)).isEqualTo("max_output_tokens");
        assertThat(metadata.getUsage().getPromptTokens()).isEqualTo(37);
        assertThat(metadata.getUsage().getCompletionTokens()).isZero();
    }

    @Test void deadlineIncludesReadingFirstBodyByte() throws Exception {
        var release = new CountDownLatch(1);
        var model = endpoint("", Duration.ofMillis(200), exchange -> await(release));
        try {
            assertThatThrownBy(() -> model.stream(PROMPT).blockLast()).hasRootCauseInstanceOf(SocketTimeoutException.class);
        } finally {
            release.countDown();
        }
    }

    @Test void heartbeatReleasesDeadlineAndDoneMarkerEndsStreamBeforeHttpBodyCloses() throws Exception {
        var release = new CountDownLatch(1);
        var model = endpoint("", Duration.ofMillis(400), exchange -> {
            write(exchange, ": heartbeat\n\n");
            try {
                Thread.sleep(800);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            }
            write(exchange, terminal("completed", Map.of("output", List.of(call("a", "first")))) + "data: [DONE]\n\n");
            await(release);
        });
        try {
            assertThat(model.stream(PROMPT).blockLast(Duration.ofSeconds(3)).getResult().getOutput().getToolCalls())
                    .extracting(AssistantMessage.ToolCall::id).containsExactly("a");
        } finally {
            release.countDown();
        }
    }

    private static void await(CountDownLatch release) {
        try {
            release.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
