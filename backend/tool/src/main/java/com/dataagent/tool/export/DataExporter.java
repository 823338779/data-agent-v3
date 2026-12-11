package com.dataagent.tool.export;

import com.dataagent.model.export.ExportFetchMode;
import com.dataagent.model.export.ExportSourceType;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

/** 将查询结果导出并落盘到对象存储的数据面抽象接口。 */
public interface DataExporter {

    record ExportDataRequest(
            UUID jobId,
            UUID buildId,
            ExportSourceType sourceType,
            ExportFetchMode fetchMode,
            String queryPayloadJson,
            String rawPrefix,
            String platformToken) {
    }

    record ExportDataResult(
            long exportedRowCount,
            List<String> partKeys,
            String schemaKey) {
    }

    ExportDataResult exportToStorage(ExportDataRequest request) throws IOException;
}
