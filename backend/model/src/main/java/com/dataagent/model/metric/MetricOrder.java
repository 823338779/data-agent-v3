package com.dataagent.model.metric;

import com.dataagent.model.tool.ToolArgumentPatterns;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.ai.tool.annotation.ToolParam;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record MetricOrder(
        @ToolParam(description = "排序字段，填指标查询名、共享分组的 dimension 完整路径或绑定分组的 name。")
        @Schema(pattern = ToolArgumentPatterns.NON_BLANK)
        String fieldId,
        @ToolParam(description = "排序方向，ASC 升序，DESC 降序。")
        @Schema(allowableValues = {"ASC", "DESC"})
        String direction) {}
