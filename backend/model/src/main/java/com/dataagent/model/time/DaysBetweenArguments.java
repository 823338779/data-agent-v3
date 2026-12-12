package com.dataagent.model.time;

import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.ai.tool.annotation.ToolParam;

public record DaysBetweenArguments(
        @ToolParam(description = "起始日期，使用 ISO 日期格式 YYYY-MM-DD，例如 2024-02-29。")
        @Schema(format = "date")
        String startDate,
        @ToolParam(description = "结束日期，格式为 YYYY-MM-DD。早于起始日期时返回负数。")
        @Schema(format = "date")
        String endDate) { }
