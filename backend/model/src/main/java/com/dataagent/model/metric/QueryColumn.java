package com.dataagent.model.metric;

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.Map;
import tools.jackson.databind.JsonNode;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record QueryColumn(String name, String type, @JsonAnyGetter Map<String, JsonNode> extensions) {}
