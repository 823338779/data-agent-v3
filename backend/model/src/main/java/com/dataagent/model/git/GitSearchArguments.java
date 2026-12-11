package com.dataagent.model.git;

import org.springframework.ai.tool.annotation.ToolParam;

public record GitSearchArguments(String branch, String query, @ToolParam(required = false) String target,
                     @ToolParam(required = false) String path, @ToolParam(required = false) Integer offset) { }
