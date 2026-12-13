package com.dataagent.app.knowledge;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import com.dataagent.app.config.RagProperties;
import com.dataagent.model.knowledge.KnowledgeChunk;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.http.HttpHost;
import org.elasticsearch.client.RestClient;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ElasticsearchKnowledgeIndexTest {

    @Test
    void legacyChunksStayInBm25ButCannotCompeteWithPrefixedVectors() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ObjectMapper mapper = new ObjectMapper();
        List<JsonNode> searches = new CopyOnWriteArrayList<>();
        List<JsonNode> written = new CopyOnWriteArrayList<>();
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().add("X-Elastic-Product", "Elasticsearch");
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                if ("HEAD".equals(exchange.getRequestMethod())) {
                    exchange.sendResponseHeaders(200, -1);
                    return;
                }
                String path = exchange.getRequestURI().getPath();
                String json;
                if (path.endsWith("_delete_by_query")) {
                    json = "{\"timed_out\":false,\"version_conflicts\":0,\"failures\":[]}";
                } else if (path.endsWith("_bulk")) {
                    String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    written.add(mapper.readTree(body.split("\n")[1]));
                    json = "{\"took\":1,\"errors\":false,\"items\":[]}";
                } else {
                    searches.add(mapper.readTree(exchange.getRequestBody()));
                    json = """
                            {"took":1,"timed_out":false,"_shards":{"total":1,"successful":1,"failed":0},
                             "hits":{"hits":[]}}
                            """;
                }
                byte[] response = json.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        RestClient rest = RestClient.builder(new HttpHost("127.0.0.1", server.getAddress().getPort())).build();
        try (RestClientTransport transport = new RestClientTransport(rest, new JacksonJsonpMapper())) {
            RagProperties properties = new RagProperties();
            ElasticsearchKnowledgeIndex index = new ElasticsearchKnowledgeIndex(new ElasticsearchClient(transport), properties);
            UUID user = UUID.randomUUID();
            List<UUID> ids = List.of(UUID.randomUUID());
            UUID document = UUID.randomUUID();
            List<KnowledgeChunk> chunks = new MarkdownDocumentChunker(800, 150)
                    .chunk(user, ids.get(0), "售后", document, "退款", "原路退回");
            index.replaceDocumentChunks(user, document, chunks, List.of(new float[]{1, 0}));
            assertTrue(written.get(0).path("embedding_prefixed").asBoolean());
            assertEquals("原路退回", written.get(0).path("content").asText());
            index.searchBm25(user, ids, "退货", 20, 1);
            index.searchKnn(user, ids, new float[]{1, 0}, 20, 0.2f);
            index.searchKnn(user, ids, new float[]{1, 0}, 20, -1);
            assertNull(searches.get(0).findValue("embedding_prefixed"));
            for (JsonNode search : searches.subList(1, 3)) {
                JsonNode filter = search.path("knn").findValue("embedding_prefixed");
                assertNotNull(filter);
                assertTrue(filter.path("value").asBoolean());
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void partialDeleteStopsReplacement() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger bulkRequests = new AtomicInteger();
        AtomicInteger deletes = new AtomicInteger();
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().add("X-Elastic-Product", "Elasticsearch");
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                if ("HEAD".equals(exchange.getRequestMethod())) {
                    exchange.sendResponseHeaders(200, -1);
                    return;
                }
                String json = "{}";
                if (exchange.getRequestURI().getPath().endsWith("_delete_by_query")) {
                    deletes.incrementAndGet();
                    json = "{\"timed_out\":true,\"version_conflicts\":0,\"failures\":[]}";
                } else {
                    bulkRequests.incrementAndGet();
                }
                byte[] response = json.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        RestClient rest = RestClient.builder(new HttpHost("127.0.0.1", server.getAddress().getPort())).build();
        try (RestClientTransport transport = new RestClientTransport(rest, new JacksonJsonpMapper())) {
            ElasticsearchKnowledgeIndex index = new ElasticsearchKnowledgeIndex(new ElasticsearchClient(transport), new RagProperties());
            UUID user = UUID.randomUUID();
            UUID doc = UUID.randomUUID();
            List<KnowledgeChunk> chunks = new MarkdownDocumentChunker(30, 0)
                    .chunk(user, UUID.randomUUID(), "库", doc, "标题", "内容");
            assertThrows(IllegalStateException.class, () ->
                    index.replaceDocumentChunks(user, doc, chunks, List.of(new float[]{1})));
            assertEquals(1, deletes.get());
            assertEquals(0, bulkRequests.get());
        } finally {
            server.stop(0);
        }
    }
}
