package com.dataagent.app.knowledge;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpenRouterEmbeddingClientTest {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    @Test
    void sendsDimensionsAndOrdersBatchEmbeddingsByIndex() throws IOException {
        AtomicReference<String> capturedAuth = new AtomicReference<>();
        AtomicReference<String> capturedBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/embeddings", exchange -> {
            capturedAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] bodyBytes = exchange.getRequestBody().readAllBytes();
            capturedBody.set(new String(bodyBytes, StandardCharsets.UTF_8));
            String response = "{\"data\":[{\"index\":1,\"embedding\":[0.2,0.3,0.4,0.5]},{\"index\":0,\"embedding\":[0.1,0.2,0.3,0.4]}]}";
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            OpenRouterEmbeddingClient client = new OpenRouterEmbeddingClient(
                    baseUrl, "test-key", "nvidia/nemotron-3.5-embed-8b:free", 4, Duration.ofSeconds(5), 16);

            List<float[]> vectors = client.embed(List.of("first", "second"));

            assertEquals("Bearer test-key", capturedAuth.get());
            JsonNode sent = OBJECT_MAPPER.readTree(capturedBody.get());
            assertEquals("nvidia/nemotron-3.5-embed-8b:free", sent.get("model").asText());
            assertEquals(4, sent.get("dimensions").asInt());
            assertEquals(2, vectors.size());
            assertEquals(0.1f, vectors.get(0)[0], 1e-6f);
            assertEquals(0.2f, vectors.get(1)[0], 1e-6f);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsUnexpectedDimensionOrHttpError() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/embeddings", exchange -> {
            String response = "{\"data\":[{\"index\":0,\"embedding\":[0.1,0.2]}]}";
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            OpenRouterEmbeddingClient client = new OpenRouterEmbeddingClient(
                    baseUrl, "test-key", "nvidia/nemotron-3.5-embed-8b:free", 4, Duration.ofSeconds(5), 16);

            IllegalStateException failure = assertThrows(IllegalStateException.class, () -> client.embed(List.of("hello")));
            assertTrue(failure.getMessage().contains("维度"));
        } finally {
            server.stop(0);
        }
    }
}
