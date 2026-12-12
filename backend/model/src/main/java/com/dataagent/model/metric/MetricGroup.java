package com.dataagent.model.metric;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

@JsonTypeInfo(use = JsonTypeInfo.Id.DEDUCTION)
@JsonSubTypes({@JsonSubTypes.Type(MetricDimension.class), @JsonSubTypes.Type(MetricBinding.class)})
public sealed interface MetricGroup permits MetricDimension, MetricBinding {}
