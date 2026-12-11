package com.dataagent.tool.export;

import com.dataagent.model.export.ExportFetchMode;
import com.dataagent.model.export.ExportSourceType;
import com.dataagent.tool.metric.DeployedQueryClient;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MetricPlatformStreamingDataExporterTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @Test
    void streamsSingleFullQueryDirectlyToCsvPartsAndSchemaJson() throws Exception {
        UUID buildId = UUID.randomUUID();
        List<String> receivedBodies = new ArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/dbt/builds/" + buildId + "/sql-queries", exchange -> {
            receivedBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            StringBuilder response = new StringBuilder();
            response.append("{\"buildId\":\"").append(buildId).append("\",");
            response.append("\"columns\":[{\"name\":\"order_id\",\"type\":\"VARCHAR\"},{\"name\":\"gmv\",\"type\":\"DECIMAL\"}],");
            response.append("\"rows\":[");
            for (int row = 1; row <= 5000; row++) {
                if (row > 1) {
                    response.append(',');
                }
                response.append("[\"ORD").append(row).append("\",").append(row).append(".50]");
            }
            response.append("]}");
            writeJson(exchange, 200, response.toString());
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            InMemoryObjectStore store = new InMemoryObjectStore();
            DeployedQueryClient client = new DeployedQueryClient(baseUrl);
            MetricPlatformStreamingDataExporter exporter = new MetricPlatformStreamingDataExporter(
                    client, store, 64 * 1024, Duration.ofSeconds(30));

            DataExporter.ExportDataRequest request = new DataExporter.ExportDataRequest(
                    UUID.randomUUID(), buildId, ExportSourceType.SQL, ExportFetchMode.SINGLE,
                    "{\"sql\":\"SELECT order_id, gmv FROM orders\"}", "raw/job-single/", "token-1");

            DataExporter.ExportDataResult result = exporter.exportToStorage(request);
            assertEquals(5000L, result.exportedRowCount());
            assertTrue(result.partKeys().size() >= 1);
            assertEquals("raw/job-single/schema.json", result.schemaKey());

            JsonNode submitted = JSON_MAPPER.readTree(receivedBodies.get(0));
            assertFalse(submitted.has("limit"), "FULL_QUERY single export must not inject preview limit");

            JsonNode schema = JSON_MAPPER.readTree(store.getBytes(result.schemaKey()));
            assertEquals(2, schema.path("columns").size());
            assertEquals("order_id", schema.at("/columns/0/name").asString());
            assertEquals("VARCHAR", schema.at("/columns/0/type").asString());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void supportsKeysetAndPartitionFallbackModes() throws Exception {
        UUID buildId = UUID.randomUUID();
        List<String> executedSqls = new ArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/dbt/builds/" + buildId + "/sql-queries", exchange -> {
            JsonNode body = JSON_MAPPER.readTree(exchange.getRequestBody().readAllBytes());
            String sql = body.path("sql").asString();
            executedSqls.add(sql);
            if (sql.contains("dt = '2026-12-01'")) {
                writeJson(exchange, 200, "{\"columns\":[{\"name\":\"id\",\"type\":\"BIGINT\"}],\"rows\":[[1],[2]]}");
            } else if (sql.contains("dt = '2026-12-02'")) {
                writeJson(exchange, 200, "{\"columns\":[{\"name\":\"id\",\"type\":\"BIGINT\"}],\"rows\":[[3]]}");
            } else if (sql.contains("id > 2")) {
                writeJson(exchange, 200, "{\"columns\":[{\"name\":\"id\",\"type\":\"BIGINT\"}],\"rows\":[[3]]}");
            } else {
                writeJson(exchange, 200, "{\"columns\":[{\"name\":\"id\",\"type\":\"BIGINT\"}],\"rows\":[[1],[2]]}");
            }
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            InMemoryObjectStore store = new InMemoryObjectStore();
            MetricPlatformStreamingDataExporter exporter = new MetricPlatformStreamingDataExporter(
                    new DeployedQueryClient(baseUrl), store, 1024 * 1024, Duration.ofSeconds(30));

            DataExporter.ExportDataResult keysetResult = exporter.exportToStorage(new DataExporter.ExportDataRequest(
                    UUID.randomUUID(), buildId, ExportSourceType.SQL, ExportFetchMode.KEYSET,
                    "{\"sql\":\"SELECT id FROM orders\",\"cursorColumn\":\"id\",\"batchSize\":2}",
                    "raw/job-keyset/", "token-1"));
            assertEquals(3L, keysetResult.exportedRowCount());
            assertEquals(2, executedSqls.size());

            executedSqls.clear();
            DataExporter.ExportDataResult partitionResult = exporter.exportToStorage(new DataExporter.ExportDataRequest(
                    UUID.randomUUID(), buildId, ExportSourceType.SQL, ExportFetchMode.PARTITION,
                    "{\"sql\":\"SELECT id FROM orders WHERE dt = ':slice'\",\"sliceValues\":[\"2026-12-01\",\"2026-12-02\"]}",
                    "raw/job-partition/", "token-1"));
            assertEquals(3L, partitionResult.exportedRowCount());
            assertEquals(2, executedSqls.size());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void metricSourceResolvesDimensionOptionIdsAndStripsPreviewFields() throws Exception {
        UUID buildId = UUID.randomUUID();
        List<String> receivedBodies = new ArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/dbt/builds/" + buildId + "/queries", exchange -> {
            receivedBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            writeJson(exchange, 200, "{\"columns\":[{\"name\":\"channel\",\"type\":\"VARCHAR\"},{\"name\":\"gmv\",\"type\":\"DECIMAL\"}],"
                    + "\"rows\":[{\"gmv\":100.5,\"channel\":\"online\"}]}");
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            InMemoryObjectStore store = new InMemoryObjectStore();
            MetricPlatformStreamingDataExporter exporter = new MetricPlatformStreamingDataExporter(
                    new DeployedQueryClient(baseUrl), store, 1024 * 1024, Duration.ofSeconds(30));

            String metricPayload = "{\"environmentId\":\"" + UUID.randomUUID() + "\",\"limit\":100,"
                    + "\"metrics\":[\"gmv\"],\"groupBy\":[{\"dimension\":\"order__channel\"}]}";
            DataExporter.ExportDataResult result = exporter.exportToStorage(new DataExporter.ExportDataRequest(
                    UUID.randomUUID(), buildId, ExportSourceType.METRIC, ExportFetchMode.SINGLE,
                    metricPayload, "raw/job-metric/", "token-1"));

            assertEquals(1L, result.exportedRowCount());
            JsonNode sent = JSON_MAPPER.readTree(receivedBodies.get(0));
            assertFalse(sent.has("environmentId"));
            assertFalse(sent.has("limit"));
            assertFalse(sent.at("/groupBy/0").has("dimension"));
            assertTrue(sent.at("/groupBy/0/optionId").isString());
            // Verify START_OBJECT row was aligned to columns order (channel,gmv) despite reversed JSON keys
            String csv = new String(store.getBytes(result.partKeys().get(0)), StandardCharsets.UTF_8);
            assertEquals("channel,gmv\nonline,100.5\n", csv);
        } finally {
            server.stop(0);
        }
    }

    private static void writeJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }

    private static final class InMemoryObjectStore implements ExportObjectStore {
        private final Map<String, byte[]> objects = new LinkedHashMap<>();

        @Override
        public void putBytes(String objectKey, byte[] content, String contentType) {
            objects.put(objectKey, content.clone());
        }

        @Override
        public void putStream(String objectKey, InputStream stream, long contentLength, String contentType) throws IOException {
            objects.put(objectKey, stream.readAllBytes());
        }

        @Override
        public InputStream getStream(String objectKey) {
            return new ByteArrayInputStream(objects.get(objectKey));
        }

        @Override
        public byte[] getBytes(String objectKey) {
            return objects.get(objectKey);
        }

        @Override
        public Optional<URI> presignDownload(String objectKey, String downloadFileName, Duration ttl) {
            return Optional.empty();
        }

        @Override
        public void deletePrefix(String prefix) {
            objects.keySet().removeIf(key -> key.startsWith(prefix));
        }
    }
}
