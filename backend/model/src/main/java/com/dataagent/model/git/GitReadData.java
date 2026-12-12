package com.dataagent.model.git;

import java.util.List;

public record GitReadData(String path, int startLine, int endLine, int totalLines,
                          List<GitReadLine> lines, Integer nextLine) {}
