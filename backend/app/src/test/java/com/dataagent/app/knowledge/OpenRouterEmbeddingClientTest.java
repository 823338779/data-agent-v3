package com.dataagent.app.knowledge;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.dataagent.app.config.RagProperties;
import com.dataagent.model.knowledge.CreateKnowledgeBaseRequest;
import com.dataagent.model.knowledge.KnowledgeRetrievalReport;
import com.dataagent.model.knowledge.SaveKnowledgeDocumentRequest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpenRouterEmbeddingClientTest {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final String MODEL = "nvidia/nemotron-3.5-embed-1b";

    private HttpServer server;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void nemotronUsesDifferentInputsForIndexingAndRetrievalWithoutChangingBm25() {
        List<JsonNode> inputs = new CopyOnWriteArrayList<>();
        server.createContext("/api/v1/embeddings", exchange -> {
            inputs.add(OBJECT_MAPPER.readTree(exchange.getRequestBody()).get("input"));
            sendEmbeddings(exchange, """
                    [{"object":"embedding","index":0,"embedding":[0.1,0.2,0.3,0.4]}]
                    """);
        });
        RagProperties properties = new RagProperties();
        assertEquals(MODEL, properties.getEmbedding().getModel());
        properties.getEmbedding().setDimensions(4);
        properties.getEmbedding().setApiKey("test-key");
        properties.getEmbedding().setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1/");
        EmbeddingClient client = new OpenRouterEmbeddingClient(properties);
        InMemoryKnowledgePersistence persistence = new InMemoryKnowledgePersistence();
        RecordingIndexStore index = new RecordingIndexStore();
        KnowledgeBaseService library = new KnowledgeBaseService(persistence.baseService(), persistence.documentService(),
                new MarkdownDocumentChunker(800, 150), client, index);
        UUID user = UUID.randomUUID();
        UUID kb = library.createKnowledgeBase(user, new CreateKnowledgeBaseRequest("实验库", "")).id();
        library.createDocument(user, kb, new SaveKnowledgeDocumentRequest("售后", "## 退款\n原路退回"));
        HybridKnowledgeRetriever retriever = new HybridKnowledgeRetriever(
                new StubKnowledgeBasePersistenceService(List.of(kb)), persistence.documentService(), index, client, properties);
        retriever.search(user, "  怎么退款  ", kb, 5);
        assertEquals("怎么退款", index.bm25Query);
        KnowledgeRetrievalReport report = retriever.preview(user, "  怎么退款  ", kb, 5);

        assertEquals("## 退款\n原路退回", index.lastChunks.get(0).content());
        assertEquals("怎么退款", index.bm25Query);
        assertEquals(List.of(OBJECT_MAPPER.valueToTree(List.of("passage: 售后\n退款\n## 退款\n原路退回")),
                OBJECT_MAPPER.valueToTree(List.of("query: 怎么退款")),
                OBJECT_MAPPER.valueToTree(List.of("query: 怎么退款"))), inputs);
        assertEquals(3, report.bm25RrfK());
        assertEquals(2, report.vectorRrfK());
        assertEquals(0.20f, report.vectorMinSimilarity());
    }

    @Test
    void requestsFloatVectorsAndRestoresInputOrderAcrossBatches() {
        AtomicReference<String> capturedAuth = new AtomicReference<>();
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        server.createContext("/api/v1/embeddings", exchange -> {
            capturedAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            requests.add(OBJECT_MAPPER.readTree(exchange.getRequestBody()));
            String data = requests.size() == 1 ? """
                    [{"object":"embedding","index":1,"embedding":[0.2,0.3,0.4,0.5]},
                     {"object":"embedding","index":0,"embedding":[0.1,0.2,0.3,0.4]}]
                    """ : """
                    [{"object":"embedding","index":0,"embedding":[0.3,0.4,0.5,0.6]}]
                    """;
            sendEmbeddings(exchange, data);
        });

        List<float[]> vectors = client("test-key").embed(List.of("first", "second", "third"));

        assertEquals("Bearer test-key", capturedAuth.get());
        assertEquals(2, requests.size());
        assertEquals(OBJECT_MAPPER.valueToTree(List.of("first", "second")), requests.get(0).get("input"));
        assertEquals(OBJECT_MAPPER.valueToTree(List.of("third")), requests.get(1).get("input"));
        for (JsonNode request : requests) {
            assertEquals(MODEL, request.get("model").asText());
            assertEquals(4, request.get("dimensions").asInt());
            assertEquals("float", request.path("encoding_format").asText());
        }
        assertEquals(3, vectors.size());
        assertEquals(0.1f, vectors.get(0)[0], 1e-6f);
        assertEquals(0.2f, vectors.get(1)[0], 1e-6f);
        assertEquals(0.3f, vectors.get(2)[0], 1e-6f);
    }

    @Test
    void rejectsUnexpectedDimension() {
        server.createContext("/api/v1/embeddings", exchange -> sendEmbeddings(exchange, """
                [{"object":"embedding","index":0,"embedding":[0.1,0.2]}]
                """));

        OpenRouterEmbeddingClient client = client("test-key");
        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> client.embed(List.of("hello")));
        assertTrue(failure.getMessage().contains("维度"));
    }

    @Test
    void reportsRateLimitWithoutRetrying() {
        AtomicInteger requests = new AtomicInteger();
        server.createContext("/api/v1/embeddings", exchange -> {
            requests.incrementAndGet();
            sendJson(exchange, 429, """
                    {"error":{"message":"Too many requests","code":429}}
                    """);
        });

        OpenRouterEmbeddingClient client = client("test-key");
        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> client.embed(List.of("hello")));
        assertEquals(1, requests.get());
        assertTrue(failure.getMessage().contains("429"));
        assertTrue(failure.getMessage().contains("Too many requests"));
    }

    @Test
    void requiresApiKeyOnlyForNonEmptyInput() {
        OpenRouterEmbeddingClient client = client("");
        assertTrue(client.embed(List.of()).isEmpty());
        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> client.embed(List.of("hello")));
        assertTrue(failure.getMessage().contains("RAG_EMBEDDING_API_KEY"));
    }

    private OpenRouterEmbeddingClient client(String apiKey) {
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1/";
        return new OpenRouterEmbeddingClient(baseUrl, apiKey, MODEL, 4, Duration.ofSeconds(5), 2);
    }

    private static void sendEmbeddings(HttpExchange exchange, String data) throws IOException {
        sendJson(exchange, 200, """
                {"object":"list","model":"%s","data":%s,"usage":{"prompt_tokens":2,"total_tokens":2}}
                """.formatted(MODEL, data));
    }

    private static void sendJson(HttpExchange exchange, int status, String response) throws IOException {
        byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
