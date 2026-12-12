package com.dataagent.model.git;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

@JsonInclude(JsonInclude.Include.NON_EMPTY)
public record GitToolError(String code, String message, List<String> missingFields,
                           String repository, String branch, String commitSha) {}
