package com.dataagent.tool.export;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** 将查询行流式写入 UTF-8 CSV 分片文件并按大小滚动上传至对象存储，避免撑爆 JVM 堆内存。 */
public final class StreamingCsvPartWriter implements AutoCloseable {

    private final ExportObjectStore objectStore;
    private final String normalizedPrefix;
    private final byte[] headerBytes;
    private final long maxPartBytes;
    private final List<String> partKeys = new ArrayList<>();

    private Path currentTempFile;
    private OutputStream currentStream;
    private long currentPartBytes;
    private long currentPartRows;
    private long totalRows;
    private int partIndex;
    private boolean closed;

    public StreamingCsvPartWriter(ExportObjectStore objectStore, String rawPrefix, List<String> columnNames, long maxPartBytes)
            throws IOException {
        this.objectStore = objectStore;
        this.normalizedPrefix = rawPrefix.endsWith("/") ? rawPrefix : rawPrefix + "/";
        this.headerBytes = formatCsvRow(columnNames).getBytes(StandardCharsets.UTF_8);
        this.maxPartBytes = maxPartBytes;
        openNextPart();
    }

    public void writeRow(List<String> values) throws IOException {
        byte[] rowBytes = formatCsvRow(values).getBytes(StandardCharsets.UTF_8);
        if (currentPartRows > 0 && currentPartBytes + rowBytes.length > maxPartBytes) {
            flushCurrentPart();
            openNextPart();
        }
        currentStream.write(rowBytes);
        currentPartBytes += rowBytes.length;
        currentPartRows++;
        totalRows++;
    }

    public long totalRowCount() {
        return totalRows;
    }

    public List<String> writtenPartKeys() throws IOException {
        close();
        return List.copyOf(partKeys);
    }

    @Override
    public void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        if (currentStream != null) {
            flushCurrentPart();
        }
    }

    public void abort() {
        if (closed) {
            return;
        }
        closed = true;
        if (currentStream != null) {
            try {
                currentStream.close();
            } catch (IOException ignored) {
            }
            currentStream = null;
        }
        if (currentTempFile != null) {
            try {
                Files.deleteIfExists(currentTempFile);
            } catch (IOException ignored) {
            }
            currentTempFile = null;
        }
    }

    private void openNextPart() throws IOException {
        partIndex++;
        currentTempFile = Files.createTempFile("export-part-", ".csv");
        currentStream = new BufferedOutputStream(Files.newOutputStream(currentTempFile), 65536);
        currentStream.write(headerBytes);
        currentPartBytes = headerBytes.length;
        currentPartRows = 0;
    }

    private void flushCurrentPart() throws IOException {
        currentStream.close();
        currentStream = null;
        String objectKey = normalizedPrefix + String.format("part-%04d.csv", partIndex);
        try {
            long contentLength = Files.size(currentTempFile);
            try (InputStream input = Files.newInputStream(currentTempFile)) {
                objectStore.putStream(objectKey, input, contentLength, "text/csv; charset=utf-8");
            }
            partKeys.add(objectKey);
        } finally {
            Files.deleteIfExists(currentTempFile);
            currentTempFile = null;
        }
    }

    private static String formatCsvRow(List<String> values) {
        StringBuilder builder = new StringBuilder();
        for (int index = 0; index < values.size(); index++) {
            if (index > 0) {
                builder.append(',');
            }
            String value = values.get(index);
            if (value == null) {
                continue;
            }
            if (needsQuoting(value)) {
                builder.append('"');
                for (int charIndex = 0; charIndex < value.length(); charIndex++) {
                    char ch = value.charAt(charIndex);
                    if (ch == '"') {
                        builder.append("\"\"");
                    } else {
                        builder.append(ch);
                    }
                }
                builder.append('"');
            } else {
                builder.append(value);
            }
        }
        builder.append('\n');
        return builder.toString();
    }

    private static boolean needsQuoting(String value) {
        for (int index = 0; index < value.length(); index++) {
            char ch = value.charAt(index);
            if (ch == ',' || ch == '"' || ch == '\n' || ch == '\r') {
                return true;
            }
        }
        return false;
    }
}
