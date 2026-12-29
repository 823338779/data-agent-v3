package com.dataagent.model.git;

import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import org.springframework.ai.tool.annotation.ToolParam;

public record GitEditArguments(
        @ToolParam(description = "仓库相对文件路径，使用 / 分隔，禁止 .、.. 和 .git 路径段，UTF-8 最多 4096 字节。")
        @Schema(minLength = 1, maxLength = 4096)
        String path,
        @ToolParam(description = "非空编辑列表，行号均基于本次编辑前的文件，范围不可重叠，同一位置只插入一次。")
        @ArraySchema(minItems = 1)
        List<GitLineEdit> edits) { }
