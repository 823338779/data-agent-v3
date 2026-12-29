package com.dataagent.model.ods;

import org.springframework.ai.tool.annotation.ToolParam;

public record OdsQueryArguments(
        @ToolParam(description = "要执行的 SQL，可用分号分隔多条语句。需要分页时在 SQL 中写 LIMIT 和 OFFSET。") String sql) {}
