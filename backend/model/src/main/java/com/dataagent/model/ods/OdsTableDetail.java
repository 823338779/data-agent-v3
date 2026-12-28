package com.dataagent.model.ods;

public record OdsTableDetail(OdsTable table, OdsPage<OdsColumn> columns, String keyModel, String keyColumns,
        String partitionKey, String distributionKey, String ddl, String ddlNote) {}
