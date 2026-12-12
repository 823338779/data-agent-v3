package com.dataagent.model.git;

import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.ai.tool.annotation.ToolParam;

public record GitBranchesArguments(
        @ToolParam(required = false, description = "分支列表页码，从 1 开始，默认 1。续页时传入上次回执的 data.nextPage。")
        @Schema(minimum = "1")
        Integer page) { }
