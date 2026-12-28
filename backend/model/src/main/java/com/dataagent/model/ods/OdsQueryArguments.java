package com.dataagent.model.ods;

import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.ai.tool.annotation.ToolParam;

public record OdsQueryArguments(
        @ToolParam(description = "单条只读语句：SHOW TABLES [LIKE '模式'] 查原生表，DESC/DESCRIBE 表名 查结构与键，SELECT 查数据（支持 JOIN、非递归 CTE、聚合与窗口函数，不允许跨库）") String sql,
        @ToolParam(required = false, description = "最多返回的行数、表数或字段数，默认 100，上限 500")
        @Schema(minimum = "1", maximum = "500") Integer limit,
        @ToolParam(required = false, description = "仅用于 SHOW TABLES 与 DESC 翻页，从第几项开始，默认 0")
        @Schema(minimum = "0") Integer offset) {}
