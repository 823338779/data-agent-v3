package com.dataagent.model.git;

import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.ai.tool.annotation.ToolParam;

public record GitEditArguments(
        @ToolParam(description = "要编辑的 UTF-8 普通文件的仓库相对文件路径，使用 / 分隔，禁止 .、.. 和 .git 路径段，UTF-8 最多 4096 字节。")
        @Schema(minLength = 1, maxLength = 4096)
        String path,
        @ToolParam(description = "create 新建文件，必传 newText 全文。replace 替换文本，必传 oldText 和 newText。delete 删除文件，只传 operation 和 path。")
        @Schema(allowableValues = {"create", "replace", "delete"})
        String operation,
        @ToolParam(required = false, description = "仅 replace 必填。原文片段须非空，在当前文件中恰好出现一次，保留原缩进和换行。")
        @Schema(minLength = 1)
        String oldText,
        @ToolParam(required = false, description = "create 时必填完整文件内容，replace 时必填替换后的片段。空字符串表示空内容，delete 时省略。")
        String newText) { }
