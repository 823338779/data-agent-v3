package com.dataagent.model.ods;

import java.util.List;

public record OdsPreparedSql(String sql, List<Object> parameters) {}
