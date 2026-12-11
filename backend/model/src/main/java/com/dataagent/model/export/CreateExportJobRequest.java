package com.dataagent.model.export;

import com.dataagent.model.export.ExportFetchMode;
import com.dataagent.model.export.ExportSourceType;
import java.util.UUID;

public record CreateExportJobRequest(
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
