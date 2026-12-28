package com.dataagent.model.ods;

public record OdsParsedQuery(OdsReadOperation operation, String likePattern, String table, OdsPreparedSql preparedSql) {}
