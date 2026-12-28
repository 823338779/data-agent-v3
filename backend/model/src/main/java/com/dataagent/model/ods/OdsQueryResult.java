package com.dataagent.model.ods;

import java.util.List;

public record OdsQueryResult(List<OdsResultColumn> columns, List<List<Object>> rows,
        int returnedRows, boolean truncated, String reason) {}
