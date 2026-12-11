package com.dataagent.model.git;

import org.springframework.ai.tool.annotation.ToolParam;

public record GitDiffArguments(@ToolParam(required = false) String path) { }
