package com.dataagent.tool.export;

import com.dataagent.model.export.ExportFetchMode;
import com.dataagent.model.export.ExportSourceType;

import java.util.UUID;

/** 工具层提交异步 Excel 导出任务的持久化回调接口。 */
public interface ExportJobCreator {

    record CreateExportJobRequest(
            UUID userId,
            String sessionId,
            String toolCallId,
            ExportSourceType sourceType,
            UUID environmentId,
            UUID buildId,
            ExportFetchMode fetchMode,
            String queryPayloadJson,
            String fileName,
            String formatScript) {
    }

    UUID createPendingJob(CreateExportJobRequest request);
}
