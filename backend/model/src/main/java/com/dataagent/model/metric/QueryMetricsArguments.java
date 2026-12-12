package com.dataagent.model.metric;

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record QueryMetricsArguments(
        String environmentId,
        String expectedBuildId,
        List<String> metrics,
        String mode,
        List<MetricGroup> groupBy,
        List<MetricFilter> filters,
        String startTime,
        String endTime,
        Integer limit,
        List<MetricOrder> orderBy,
        @JsonAnyGetter Map<String, JsonNode> extensions) {}
