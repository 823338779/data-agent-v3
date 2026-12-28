package com.dataagent.model.ods;

import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.ai.tool.annotation.ToolParam;

public record OdsListArguments(
        @ToolParam(required = false, description = "按字面匹配的表名片段") String keyword,
        @ToolParam(required = false, description = "从第几项开始，默认 0") @Schema(minimum = "0") Integer offset,
        @ToolParam(required = false, description = "每页条数，默认 50，最多 100") @Schema(minimum = "1", maximum = "100") Integer limit) {}
