package com.dataagent.model.git;

import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.ai.tool.annotation.ToolParam;

public record GitLineEdit(
        @ToolParam(description = "起始行，从 1 开始，包含该行。")
        @Schema(minimum = "1")
        Integer startLine,
        @ToolParam(description = "结束行，包含该行。设为 startLine - 1 表示在起始行前插入，追加时传 startLine=总行数+1、endLine=总行数。")
        @Schema(minimum = "0")
        Integer endLine,
        @ToolParam(description = "替换或插入的完整行，保留缩进，多行用换行符分隔。空字符串删除指定行。")
        String newText) { }
