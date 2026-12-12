package com.dataagent.model.git;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

public record GitSearchData(List<GitSearchMatch> matches, Integer nextOffset,
                            @JsonInclude(JsonInclude.Include.NON_NULL) String suggestedPath) {}
