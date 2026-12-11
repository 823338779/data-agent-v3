package com.dataagent.tool.export;

import com.dataagent.model.export.ExportFetchMode;
import com.dataagent.model.export.ExportSourceType;
import com.dataagent.tool.metric.DeployedQueryClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/** 复用现有指标平台查询接口，以 FULL_QUERY 流式读取并写入 S3/MinIO CSV 分片。 */
public class MetricPlatformStreamingDataExporter implements DataExporter {

    private static final int DEFAULT_KEYSET_BATCH_SIZE = 10000;
    private static final Pattern SAFE_IDENTIFIER = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_]*$");
    private static final Set<String> NUMERIC_TYPES = Set.of(
            "TINYINT", "SMALLINT", "INT", "INTEGER", "BIGINT", "LARGEINT", "FLOAT", "DOUBLE", "DECIMAL", "NUMERIC");

    private final DeployedQueryClient queryClient;
    private final ExportObjectStore objectStore;
    private final long maxPartBytes;
    private final Duration readTimeout;

    public MetricPlatformStreamingDataExporter(DeployedQueryClient queryClient, ExportObjectStore objectStore,
            long maxPartBytes, Duration readTimeout) {
        this.queryClient = queryClient;
        this.objectStore = objectStore;
        this.maxPartBytes = maxPartBytes;
        this.readTimeout = readTimeout;
    }

    @Override
    public ExportDataResult exportToStorage(ExportDataRequest request) throws IOException {
        ObjectNode queryPayload = (ObjectNode) DeployedQueryClient.JSON_MAPPER.readTree(request.queryPayloadJson());
        String normalizedPrefix = request.rawPrefix().endsWith("/") ? request.rawPrefix() : request.rawPrefix() + "/";
        AtomicReference<List<DeployedQueryClient.ColumnMetadata>> schemaColumns = new AtomicReference<>();
        AtomicReference<StreamingCsvPartWriter> csvWriterRef = new AtomicReference<>();

        boolean succeeded = false;
        try {
            if (request.sourceType() == ExportSourceType.METRIC) {
                ObjectNode metricBody = queryPayload.deepCopy();
                metricBody.remove("environmentId");
                metricBody.remove("expectedBuildId");
                metricBody.remove("limit");
                metricBody.put("mode", "QUERY");
                DeployedQueryClient.resolveMetricDimensionPaths(metricBody, request.buildId().toString());
                streamIntoWriter(request, "/queries", metricBody, schemaColumns, csvWriterRef);
            } else {
                executeSqlExport(request, queryPayload, schemaColumns, csvWriterRef);
            }

            StreamingCsvPartWriter writer = csvWriterRef.get();
            List<String> partKeys;
            long exportedRows;
            if (writer == null) {
                List<DeployedQueryClient.ColumnMetadata> emptyCols = schemaColumns.get() == null ? List.of() : schemaColumns.get();
                List<String> colNames = new ArrayList<>(emptyCols.size());
                for (DeployedQueryClient.ColumnMetadata col : emptyCols) {
                    colNames.add(col.name());
                }
                try (StreamingCsvPartWriter emptyWriter = new StreamingCsvPartWriter(objectStore, normalizedPrefix, colNames, maxPartBytes)) {
                    partKeys = emptyWriter.writtenPartKeys();
                    exportedRows = emptyWriter.totalRowCount();
                }
            } else {
                partKeys = writer.writtenPartKeys();
                exportedRows = writer.totalRowCount();
            }

            String schemaKey = normalizedPrefix + "schema.json";
            byte[] schemaBytes = buildSchemaJson(schemaColumns.get() == null ? List.of() : schemaColumns.get())
                    .getBytes(StandardCharsets.UTF_8);
            objectStore.putBytes(schemaKey, schemaBytes, "application/json; charset=utf-8");
            succeeded = true;
            return new ExportDataResult(exportedRows, partKeys, schemaKey);
        } finally {
            StreamingCsvPartWriter writer = csvWriterRef.get();
            if (writer != null) {
                if (succeeded) {
                    writer.close();
                } else {
                    writer.abort();
                }
            }
        }
    }

    private void executeSqlExport(ExportDataRequest request, ObjectNode queryPayload,
            AtomicReference<List<DeployedQueryClient.ColumnMetadata>> schemaColumns,
            AtomicReference<StreamingCsvPartWriter> csvWriterRef) throws IOException {
        String baseSql = queryPayload.path("sql").asString();
        if (request.fetchMode() == ExportFetchMode.SINGLE) {
            ObjectNode body = DeployedQueryClient.JSON_MAPPER.createObjectNode().put("sql", baseSql);
            streamIntoWriter(request, "/sql-queries", body, schemaColumns, csvWriterRef);
            return;
        }
        if (request.fetchMode() == ExportFetchMode.PARTITION) {
            JsonNode sliceValues = queryPayload.path("sliceValues");
            for (JsonNode slice : sliceValues) {
                String sliceSql = baseSql.replace(":slice", slice.asString());
                ObjectNode body = DeployedQueryClient.JSON_MAPPER.createObjectNode().put("sql", sliceSql);
                streamIntoWriter(request, "/sql-queries", body, schemaColumns, csvWriterRef);
            }
            return;
        }
        String cursorColumn = queryPayload.path("cursorColumn").asString();
        if (!SAFE_IDENTIFIER.matcher(cursorColumn).matches()) {
            throw new IllegalArgumentException("KEYSET 游标列名不合法：" + cursorColumn);
        }
        int batchSize = queryPayload.path("batchSize").asInt(DEFAULT_KEYSET_BATCH_SIZE);
        String lastCursorValue = null;
        boolean cursorIsNumeric = false;
        while (true) {
            String pageSql = buildKeysetSql(baseSql, cursorColumn, lastCursorValue, cursorIsNumeric, batchSize);
            ObjectNode body = DeployedQueryClient.JSON_MAPPER.createObjectNode()
                    .put("sql", pageSql)
                    .put("limit", batchSize);
            AtomicLong pageRowCount = new AtomicLong();
            AtomicReference<String> pageLastCursor = new AtomicReference<>();
            streamIntoWriter(request, "/sql-queries", body, schemaColumns, csvWriterRef, cursorColumn, pageRowCount, pageLastCursor);
            if (pageRowCount.get() < batchSize || pageLastCursor.get() == null) {
                break;
            }
            cursorIsNumeric = isColumnNumeric(schemaColumns.get(), cursorColumn);
            lastCursorValue = pageLastCursor.get();
        }
    }

    private void streamIntoWriter(ExportDataRequest request, String endpoint, ObjectNode body,
            AtomicReference<List<DeployedQueryClient.ColumnMetadata>> schemaColumns,
            AtomicReference<StreamingCsvPartWriter> csvWriterRef) throws IOException {
        streamIntoWriter(request, endpoint, body, schemaColumns, csvWriterRef, null, null, null);
    }

    private void streamIntoWriter(ExportDataRequest request, String endpoint, ObjectNode body,
            AtomicReference<List<DeployedQueryClient.ColumnMetadata>> schemaColumns,
            AtomicReference<StreamingCsvPartWriter> csvWriterRef, String cursorColumn,
            AtomicLong pageRowCount, AtomicReference<String> pageLastCursor) throws IOException {
        AtomicReference<Integer> cursorIndexRef = new AtomicReference<>(-1);
        queryClient.streamQueryRows(request.buildId(), endpoint, body, request.platformToken(), readTimeout,
                new DeployedQueryClient.RowStreamConsumer() {
                    @Override
                    public void onColumns(List<DeployedQueryClient.ColumnMetadata> columns) throws IOException {
                        if (schemaColumns.get() == null) {
                            schemaColumns.set(columns);
                            List<String> columnNames = new ArrayList<>(columns.size());
                            for (DeployedQueryClient.ColumnMetadata col : columns) {
                                columnNames.add(col.name());
                            }
                            csvWriterRef.set(new StreamingCsvPartWriter(objectStore, request.rawPrefix(), columnNames, maxPartBytes));
                        }
                        if (cursorColumn != null) {
                            List<DeployedQueryClient.ColumnMetadata> cols = schemaColumns.get();
                            for (int index = 0; index < cols.size(); index++) {
                                if (cursorColumn.equalsIgnoreCase(cols.get(index).name())) {
                                    cursorIndexRef.set(index);
                                    break;
                                }
                            }
                            if (cursorIndexRef.get() < 0) {
                                throw new IllegalArgumentException("KEYSET 游标列在查询结果中不存在：" + cursorColumn);
                            }
                        }
                    }

                    @Override
                    public void onRow(List<String> values) throws IOException {
                        csvWriterRef.get().writeRow(values);
                        if (pageRowCount != null) {
                            pageRowCount.incrementAndGet();
                        }
                        int cursorIndex = cursorIndexRef.get();
                        if (pageLastCursor != null && cursorIndex >= 0 && cursorIndex < values.size()) {
                            pageLastCursor.set(values.get(cursorIndex));
                        }
                    }
                });
    }

    private static String buildKeysetSql(String baseSql, String cursorColumn, String lastCursorValue,
            boolean cursorIsNumeric, int batchSize) {
        String cleanBase = baseSql.trim();
        if (cleanBase.endsWith(";")) {
            cleanBase = cleanBase.substring(0, cleanBase.length() - 1);
        }
        StringBuilder builder = new StringBuilder();
        builder.append("SELECT * FROM (").append(cleanBase).append(") AS _export_src");
        if (lastCursorValue != null) {
            String literal = cursorIsNumeric ? lastCursorValue : "'" + lastCursorValue.replace("'", "''") + "'";
            builder.append(" WHERE ").append(cursorColumn).append(" > ").append(literal);
        }
        builder.append(" ORDER BY ").append(cursorColumn).append(" ASC LIMIT ").append(batchSize);
        return builder.toString();
    }

    private static boolean isColumnNumeric(List<DeployedQueryClient.ColumnMetadata> columns, String cursorColumn) {
        if (columns == null) {
            return false;
        }
        for (DeployedQueryClient.ColumnMetadata col : columns) {
            if (cursorColumn.equalsIgnoreCase(col.name())) {
                return NUMERIC_TYPES.contains(col.type().toUpperCase());
            }
        }
        return false;
    }

    private static String buildSchemaJson(List<DeployedQueryClient.ColumnMetadata> columns) {
        ObjectNode root = DeployedQueryClient.JSON_MAPPER.createObjectNode();
        ArrayNode array = root.putArray("columns");
        for (DeployedQueryClient.ColumnMetadata col : columns) {
            array.addObject().put("name", col.name()).put("type", col.type());
        }
        return DeployedQueryClient.JSON_MAPPER.writeValueAsString(root);
    }
}
