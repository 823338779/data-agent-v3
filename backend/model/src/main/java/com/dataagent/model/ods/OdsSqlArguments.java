package com.dataagent.model.ods;

import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.ai.tool.annotation.ToolParam;

public record OdsSqlArguments(
        @ToolParam(description = "只读 SELECT，可用 JOIN、非递归 CTE、聚合及窗口函数，不允许跨库") String sql,
        @ToolParam(required = false, description = "最多返回的行数，默认 100，上限 500")
        @Schema(minimum = "1", maximum = "500") Integer limit) {}
