package com.dataagent.model.git;

import org.springframework.ai.tool.annotation.ToolParam;

public record GitDiscardArguments(@ToolParam(required = false) String path) { }
