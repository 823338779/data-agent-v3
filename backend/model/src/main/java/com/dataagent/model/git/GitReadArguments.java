package com.dataagent.model.git;

import com.dataagent.model.tool.ToolArgumentPatterns;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.ai.tool.annotation.ToolParam;

public record GitReadArguments(
        @ToolParam(description = "当前账号绑定仓库的已有分支名，可从 git_branches 获取。")
        @Schema(pattern = ToolArgumentPatterns.NON_BLANK)
        String branch,
        @ToolParam(description = "要读取的 UTF-8 普通文件的仓库相对路径，使用 / 分隔，禁止 . 和 .. 路径段，UTF-8 最多 4096 字节。")
        @Schema(minLength = 1, maxLength = 4096)
        String path,
        @ToolParam(required = false, description = "起始行号，包含该行，默认 1。续读同一文件时传入上次回执的 data.nextLine。")
        @Schema(minimum = "1")
        Integer startLine,
        @ToolParam(required = false, description = "结束行号，包含该行，须大于等于 startLine。省略时读到文件末尾或单次读取上限，每次最多 200 行。")
        @Schema(minimum = "1")
        Integer endLine) { }
