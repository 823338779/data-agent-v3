package com.dataagent.model.git;

import org.springframework.ai.tool.annotation.ToolParam;

public record GitBranchesArguments(@ToolParam(required = false) Integer page) { }
