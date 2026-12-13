package com.dataagent.model.metric;

import com.dataagent.model.tool.ToolArgumentPatterns;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.ai.tool.annotation.ToolParam;
import tools.jackson.databind.JsonNode;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record MetricFilter(
        @ToolParam(description = "用于筛选的完整 MetricFlow 维度路径，从 Git 中的 dbt YAML 模型推导。")
        @Schema(pattern = ToolArgumentPatterns.NON_BLANK)
        String dimension,
        @ToolParam(description = "比较维度与给定值。IN 表示匹配列表中的任一值。")
        @Schema(allowableValues = {"=", "!=", ">", ">=", "<", "<=", "IN"})
        String operator,
        @ToolParam(description = "按维度的实际类型填写字符串、数字或布尔值。IN 使用含 1 到 100 个值的数组，其他运算符使用单值。")
        @Schema(implementation = Object.class)
        JsonNode value) {}
