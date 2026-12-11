package com.dataagent.tool.export;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StreamingCsvPartWriterTest {

    @Test
    void escapesCommasQuotesAndNewlinesAndPreservesLongNumericIds() throws IOException {
        InMemoryObjectStore store = new InMemoryObjectStore();
        try (StreamingCsvPartWriter writer = new StreamingCsvPartWriter(
                store, "raw/job-1/", List.of("id", "note", "multi"), 1024 * 1024)) {
            writer.writeRow(List.of("12345678901234567890", "a,b \"quoted\"", "line1\nline2"));
            assertEquals(1L, writer.totalRowCount());
        }

        assertEquals(List.of("raw/job-1/part-0001.csv"), store.keys());
        String csv = new String(store.getBytes("raw/job-1/part-0001.csv"), StandardCharsets.UTF_8);
        assertEquals("id,note,multi\n12345678901234567890,\"a,b \"\"quoted\"\"\",\"line1\nline2\"\n", csv);
    }

    @Test
    void splitsIntoMultiplePartFilesWhenMaxPartBytesExceeded() throws IOException {
        InMemoryObjectStore store = new InMemoryObjectStore();
        List<String> writtenKeys;
        long totalRows;
        try (StreamingCsvPartWriter writer = new StreamingCsvPartWriter(
                store, "raw/job-2/", List.of("order_id", "amount"), 128)) {
            for (int index = 1; index <= 20; index++) {
                writer.writeRow(List.of("ORD-20261211-" + index, String.valueOf(index * 100)));
            }
            totalRows = writer.totalRowCount();
            writtenKeys = writer.writtenPartKeys();
        }

        assertEquals(20L, totalRows);
        assertTrue(writtenKeys.size() > 1);
        assertEquals("raw/job-2/part-0001.csv", writtenKeys.get(0));
        assertEquals("raw/job-2/part-0002.csv", writtenKeys.get(1));
        for (String key : writtenKeys) {
            String csv = new String(store.getBytes(key), StandardCharsets.UTF_8);
            assertTrue(csv.startsWith("order_id,amount\n"), "Each part must start with header: " + key);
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

        List<String> keys() {
            return List.copyOf(objects.keySet());
        }
    }
}
