package com.dataagent.model.git;

import com.fasterxml.jackson.annotation.JsonInclude;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record GitSearchMatch(String path, Integer line, String text, String before, String after) {}
