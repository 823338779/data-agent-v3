package com.dataagent.model.git;

import org.springframework.ai.tool.annotation.ToolParam;

public record GitReadArguments(String branch, String path, @ToolParam(required = false) Integer startLine,
                     @ToolParam(required = false) Integer endLine) { }
