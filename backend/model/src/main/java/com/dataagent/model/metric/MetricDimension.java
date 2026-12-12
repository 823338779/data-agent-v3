package com.dataagent.model.metric;

import com.fasterxml.jackson.annotation.JsonInclude;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record MetricDimension(String dimension, String grain) {}
