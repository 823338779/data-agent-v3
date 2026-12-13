package com.dataagent.model.metric;

import com.dataagent.model.tool.ToolArgumentPatterns;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.ai.tool.annotation.ToolParam;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record MetricDimension(
        @ToolParam(description = "从 Git 中的 dbt YAML 模型推导的完整 MetricFlow 维度路径，例如 order_item__sales_channel。")
        @Schema(pattern = ToolArgumentPatterns.NON_BLANK)
        String dimension,
        @ToolParam(required = false, description = "时间维度的汇总粒度，例如对 metric_time__day 按月汇总填 month。普通维度省略。")
        @Schema(pattern = ToolArgumentPatterns.NON_BLANK)
        String grain) implements MetricGroup {}
