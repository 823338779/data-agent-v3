package com.dataagent.model.git;

import com.fasterxml.jackson.annotation.JsonInclude;

/** 远端以 commitSha 定位快照，草稿以 baseCommitSha 和 view 标识。 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record GitSnapshotResponse<D>(String repository, String branch, String commitSha,
                                     String baseCommitSha, String view, D data) {}
