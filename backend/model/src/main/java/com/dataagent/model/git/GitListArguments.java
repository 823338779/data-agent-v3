package com.dataagent.model.git;

import org.springframework.ai.tool.annotation.ToolParam;

public record GitListArguments(String branch, @ToolParam(required = false) String path,
                     @ToolParam(required = false) Integer offset) { }
