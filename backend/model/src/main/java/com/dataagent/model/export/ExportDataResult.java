package com.dataagent.model.export;

import java.util.List;

public record ExportDataResult(
        long exportedRowCount,
        List<String> partKeys,
        String schemaKey) {
}
