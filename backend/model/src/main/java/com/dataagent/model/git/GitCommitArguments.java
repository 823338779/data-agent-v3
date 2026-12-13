package com.dataagent.model.git;

import com.dataagent.model.tool.ToolArgumentPatterns;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.ai.tool.annotation.ToolParam;

public record GitCommitArguments(
        @ToolParam(description = "本次提交的非空说明，概括当前草稿的修改内容。查询既有提交结果时沿用原说明。")
        @Schema(pattern = ToolArgumentPatterns.NON_BLANK)
        String message) { }
