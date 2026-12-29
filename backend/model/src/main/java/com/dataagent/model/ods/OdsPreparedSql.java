package com.dataagent.model.ods;

import java.util.List;
import java.util.Set;

public record OdsPreparedSql(String sql, List<Object> parameters, Set<String> diagnosticNames) {}
