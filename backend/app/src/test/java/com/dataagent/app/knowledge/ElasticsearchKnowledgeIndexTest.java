package com.dataagent.app.knowledge;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import com.dataagent.app.config.RagProperties;
import com.dataagent.model.knowledge.KnowledgeChunk;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.http.HttpHost;
import org.elasticsearch.client.RestClient;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ElasticsearchKnowledgeIndexTest {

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
