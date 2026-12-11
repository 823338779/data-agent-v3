package com.dataagent.tool.export;

import com.dataagent.model.export.ExportDataRequest;
import com.dataagent.model.metric.QueryColumnMetadata;
import com.dataagent.tool.metric.QueryRowStreamConsumer;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

final class ExportCsvRowStreamConsumer implements QueryRowStreamConsumer {
    private final ExportObjectStore objectStore;
    private final ExportDataRequest request;
    private final long maxPartBytes;
    private final AtomicReference<List<QueryColumnMetadata>> schemaColumns;
    private final AtomicReference<StreamingCsvPartWriter> csvWriterRef;
    private final String cursorColumn;
    private final AtomicLong pageRowCount;
    private final AtomicReference<String> pageLastCursor;
    private final AtomicReference<Integer> cursorIndexRef = new AtomicReference<>(-1);

    ExportCsvRowStreamConsumer(ExportObjectStore objectStore, ExportDataRequest request, long maxPartBytes,
            AtomicReference<List<QueryColumnMetadata>> schemaColumns, AtomicReference<StreamingCsvPartWriter> csvWriterRef,
            String cursorColumn, AtomicLong pageRowCount, AtomicReference<String> pageLastCursor) {
        this.objectStore = objectStore;
        this.request = request;
        this.maxPartBytes = maxPartBytes;
        this.schemaColumns = schemaColumns;
        this.csvWriterRef = csvWriterRef;
        this.cursorColumn = cursorColumn;
        this.pageRowCount = pageRowCount;
        this.pageLastCursor = pageLastCursor;
    }

    @Override
    public void onColumns(List<QueryColumnMetadata> columns) throws IOException {
        if (schemaColumns.get() == null) {
            schemaColumns.set(columns);
            List<String> columnNames = new ArrayList<>(columns.size());
            for (QueryColumnMetadata col : columns) {
                columnNames.add(col.name());
            }
            csvWriterRef.set(new StreamingCsvPartWriter(objectStore, request.rawPrefix(), columnNames, maxPartBytes));
        }
        if (cursorColumn != null) {
            List<QueryColumnMetadata> cols = schemaColumns.get();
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
}
