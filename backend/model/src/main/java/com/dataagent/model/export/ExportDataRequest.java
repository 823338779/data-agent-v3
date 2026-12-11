package com.dataagent.model.export;

import com.dataagent.model.export.ExportFetchMode;
import com.dataagent.model.export.ExportSourceType;
import java.util.UUID;

public record ExportDataRequest(
        UUID jobId,
        UUID buildId,
        ExportSourceType sourceType,
        ExportFetchMode fetchMode,
        String queryPayloadJson,
        String rawPrefix,
        String platformToken) {
}
