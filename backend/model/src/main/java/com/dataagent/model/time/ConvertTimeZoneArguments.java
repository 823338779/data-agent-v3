package com.dataagent.model.time;

import com.dataagent.model.tool.ToolArgumentPatterns;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.ai.tool.annotation.ToolParam;

public record ConvertTimeZoneArguments(
        @ToolParam(description = "原日期时间，使用带 UTC 偏移量或 Z 的 ISO 8601 格式，例如 2026-12-02T23:30:00-05:00。")
        @Schema(format = "date-time")
        String dateTime,
        @ToolParam(description = "换算后的目标 IANA 时区名称，例如 Asia/Tokyo。")
        @Schema(pattern = ToolArgumentPatterns.NON_BLANK)
        String targetZone) { }
