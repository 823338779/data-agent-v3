package com.dataagent.model.metric;

import com.dataagent.model.tool.ToolArgumentPatterns;
import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import java.util.Map;
import org.springframework.ai.tool.annotation.ToolParam;
import tools.jackson.databind.JsonNode;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record QueryMetricsArguments(
        @ToolParam(description = "指标部署的目标环境 UUID。只有环境名时先确认对应 ID。")
        @Schema(format = "uuid")
        String environmentId,
        @ToolParam(required = false, description = "首次查询省略。续查或对比时填上次回执的 scope.buildId，确保使用同一构建。")
        @Schema(format = "uuid")
        String expectedBuildId,
        @ToolParam(description = "要计算的 dbt 语义指标查询名，填写 1 到 100 个非空名称，例如 sales_amount。")
        @ArraySchema(minItems = 1, maxItems = 100, schema = @Schema(pattern = ToolArgumentPatterns.NON_BLANK))
        List<String> metrics,
        @ToolParam(required = false, description = "默认 QUERY 返回数据行和列，EXPLAIN 只返回生成的 SQL。")
        @Schema(allowableValues = {"QUERY", "EXPLAIN"}, defaultValue = "QUERY")
        String mode,
        @ToolParam(required = false, description = "按共享维度或跨指标绑定分组，最多 100 项。查询总体时省略。")
        @ArraySchema(maxItems = 100, schema = @Schema(implementation = Object.class, oneOf = {MetricDimension.class, MetricBinding.class}))
        List<MetricGroup> groupBy,
        @ToolParam(required = false, description = "限定参与计算的记录，最多 100 个条件，各条件同时生效。")
        @ArraySchema(maxItems = 100)
        List<MetricFilter> filters,
        @ToolParam(required = false, description = "查询起点，使用带时区偏移的 ISO 8601 时间，如 2026-11-01T00:00:00+08:00。可单独指定。")
        @Schema(format = "date-time")
        String startTime,
        @ToolParam(required = false, description = "查询终点，使用带时区偏移的 ISO 8601 时间。可单独指定，未限定终点时省略。")
        @Schema(format = "date-time")
        String endTime,
        @ToolParam(required = false, description = "最多返回的结果行数，默认 1000，范围 1 到 100000。取前几名时配合 orderBy 使用。")
        @Schema(minimum = "1", maximum = "100000")
        Integer limit,
        @ToolParam(required = false, description = "按优先级依次填写排序条件，最多 100 项。")
        @ArraySchema(maxItems = 100)
        List<MetricOrder> orderBy,
        @Schema(hidden = true)
        @JsonAnyGetter Map<String, JsonNode> extensions) {}
