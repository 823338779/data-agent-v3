package com.dataagent.model.time;

import com.dataagent.model.tool.ToolArgumentPatterns;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.ai.tool.annotation.ToolParam;

public record CurrentTimeArguments(
        @ToolParam(description = "要查询当前日期和时间的 IANA 时区名称，例如 Asia/Shanghai。")
        @Schema(pattern = ToolArgumentPatterns.NON_BLANK)
        String zone) { }
