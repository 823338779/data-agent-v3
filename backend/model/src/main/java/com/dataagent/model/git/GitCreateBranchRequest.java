package com.dataagent.model.git;

import jakarta.validation.constraints.NotBlank;

public record GitCreateBranchRequest(@NotBlank String repositoryName, @NotBlank String baseBranch,
                                     @NotBlank String branchName) {}
