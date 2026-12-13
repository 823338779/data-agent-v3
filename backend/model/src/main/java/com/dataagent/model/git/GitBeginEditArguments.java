package com.dataagent.model.git;

import com.dataagent.model.tool.ToolArgumentPatterns;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.ai.tool.annotation.ToolParam;

public record GitBeginEditArguments(
        @ToolParam(description = "开始或恢复草稿的已有分支名，须与当前会话未提交草稿的分支一致。")
        @Schema(pattern = ToolArgumentPatterns.NON_BLANK)
        String branch) { }
