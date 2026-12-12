package com.dataagent.model.metric;

import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.databind.JsonNode;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record MetricFilter(String dimension, String operator, JsonNode value) {}
