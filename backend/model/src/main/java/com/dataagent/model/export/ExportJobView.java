package com.dataagent.model.export;

import java.time.Instant;
import java.util.UUID;

/** 返回给前端的 Excel 异步导出任务状态与产物视图。 */
public record ExportJobView(
        UUID id,
        ExportJobStatus status,
        String fileName,
        Long exportedRowCount,
        Long rowCount,
        Long fileSizeBytes,
        Integer partCount,
        String errorMessage,
        Instant createdAt,
        Instant expiresAt,
        boolean downloadable) {
}
