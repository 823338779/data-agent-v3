package com.dataagent.model.metric;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.Map;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record MetricGroup(String dimension, String grain, String name, Map<String, MetricDimension> bindings) {}
