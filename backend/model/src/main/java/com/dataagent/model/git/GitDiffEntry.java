package com.dataagent.model.git;

public record GitDiffEntry(String path, String operation, String diff, boolean truncated) {}
