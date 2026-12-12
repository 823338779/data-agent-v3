package com.dataagent.model.metric;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.Map;
import org.springframework.ai.tool.annotation.ToolParam;

public record MetricBinding(
        @ToolParam(description = "跨指标对齐后的唯一输出列名。以小写字母开头，只含小写字母、数字和下划线，最长 63 个字符。")
        @Schema(pattern = "^[a-z][a-z0-9_]{0,62}$")
        String name,
        @ToolParam(description = "以每个指标查询名为键，分别指定维度路径。必须覆盖全部 metrics，对齐时间维度时使用相同的 grain。")
        @Schema(minProperties = 1)
        Map<String, MetricDimension> bindings) implements MetricGroup {}
