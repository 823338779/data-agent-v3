package com.dataagent.model.web;

import com.dataagent.model.tool.ToolArgumentPatterns;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.ai.tool.annotation.ToolParam;

public record WebSearchArguments(
        @ToolParam(description = "用于检索公开网页的关键词或简短问题，不得包含凭据、个人信息或内部业务数据。")
        @Schema(pattern = ToolArgumentPatterns.NON_BLANK, maxLength = 400)
        String query,
        @ToolParam(required = false, description = "最多返回几条结果，1 至 10 条，默认 5 条。")
        @Schema(minimum = "1", maximum = "10")
        Integer maxResults) {}
