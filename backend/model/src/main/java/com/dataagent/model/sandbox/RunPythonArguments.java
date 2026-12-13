package com.dataagent.model.sandbox;

import com.dataagent.model.tool.ToolArgumentPatterns;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.ai.tool.annotation.ToolParam;

public record RunPythonArguments(
        @ToolParam(description = "在 Python 3.12 沙箱中执行的非空完整脚本，UTF-8 最多 64 KiB。仅用脚本内的示例数据，不得包含业务查询结果或凭据。")
        @Schema(pattern = ToolArgumentPatterns.NON_BLANK, maxLength = 65536)
        String code) {}
