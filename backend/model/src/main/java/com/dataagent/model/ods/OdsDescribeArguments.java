package com.dataagent.model.ods;

import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.ai.tool.annotation.ToolParam;

public record OdsDescribeArguments(
        @ToolParam(description = "当前库的单个原生表名，不加库名前缀") String table,
        @ToolParam(required = false, description = "从第几项开始，默认 0") @Schema(minimum = "0") Integer offset,
        @ToolParam(required = false, description = "每页条数，默认 50，最多 100") @Schema(minimum = "1", maximum = "100") Integer limit,
        @ToolParam(required = false, description = "是否附带已移除表属性的建表定义，默认关闭") Boolean includeDdl) {}
