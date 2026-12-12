package com.dataagent.model.git;

import java.util.List;

public record GitChangeSetResponse(
        String changeSetId,
        String repository,
        String branch,
        String baseCommitSha,
        GitChangeSetStatus status,
        List<GitChangedFile> files,
        String committedSha,
        String commitUrl) implements GitDiscardResponse {}
