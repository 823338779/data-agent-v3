package com.dataagent.model.git;

import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.ai.tool.annotation.ToolParam;

public record GitDeleteArguments(
        @ToolParam(description = "仓库相对文件路径，使用 / 分隔，禁止 .、.. 和 .git 路径段，UTF-8 最多 4096 字节。")
        @Schema(minLength = 1, maxLength = 4096)
        String path) { }
