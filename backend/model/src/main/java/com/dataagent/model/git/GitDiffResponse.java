package com.dataagent.model.git;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import java.util.List;

public record GitDiffResponse(@JsonUnwrapped GitChangeSetResponse changeSet, List<GitDiffEntry> diffs) {}
