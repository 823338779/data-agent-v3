package com.dataagent.model.metric;

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record QueryMetricsResponse(
        String buildId,
        String commitSha,
        List<QueryColumn> columns,
        List<List<JsonNode>> rows,
        Boolean resultTruncated,
        String sql,
        JsonNode normalizedTimeRange,
        String businessTimezone,
        QueryScope scope,
        @JsonAnyGetter Map<String, JsonNode> extensions) {}
