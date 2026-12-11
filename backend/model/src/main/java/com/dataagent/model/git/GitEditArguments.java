package com.dataagent.model.git;

import org.springframework.ai.tool.annotation.ToolParam;

public record GitEditArguments(String path, String operation, @ToolParam(required = false) String oldText,
                     @ToolParam(required = false) String newText) { }
