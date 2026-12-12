package com.dataagent.model.git;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record GitBranchesData(List<String> branches, Long nextPage) {}
