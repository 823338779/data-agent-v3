package com.dataagent.model.git;

import com.dataagent.model.tool.ToolArgumentPatterns;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.ai.tool.annotation.ToolParam;

public record GitSearchArguments(
        @ToolParam(description = "当前账号绑定仓库的已有分支名，可从 git_branches 获取。")
        @Schema(pattern = ToolArgumentPatterns.NON_BLANK)
        String branch,
        @ToolParam(description = "区分大小写的单行字面文本，长度 1 到 256 个字符，不含换行、回车或 NUL，不使用正则表达式。")
        @Schema(minLength = 1, maxLength = 256, pattern = "^[^\\r\\n\\u0000]+$")
        String query,
        @ToolParam(required = false, description = "content 逐字搜索文件内容，path 匹配完整相对路径中的子串。默认为 content。")
        @Schema(allowableValues = {"content", "path"}, defaultValue = "content")
        String target,
        @ToolParam(required = false, description = "限定搜索范围的仓库相对目录或文件路径，使用 / 分隔，UTF-8 最多 4096 字节。省略时搜索整个仓库。")
        @Schema(maxLength = 4096)
        String path,
        @ToolParam(required = false, description = "跳过的命中数，默认 0。续页时沿用原搜索条件，传入上次回执的 data.nextOffset。")
        @Schema(minimum = "0")
        Integer offset) { }
