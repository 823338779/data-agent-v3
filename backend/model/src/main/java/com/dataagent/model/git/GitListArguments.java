package com.dataagent.model.git;

import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.ai.tool.annotation.ToolParam;

public record GitListArguments(
        @ToolParam(required = false, description = "仓库相对目录路径，使用 / 分隔，UTF-8 最多 4096 字节。省略或传 . 表示根目录。")
        @Schema(maxLength = 4096)
        String path,
        @ToolParam(required = false, description = "从目录开头跳过的条目数，默认 0。续页时沿用 path，传入上次回执的 data.nextOffset。")
        @Schema(minimum = "0")
        Integer offset) { }
