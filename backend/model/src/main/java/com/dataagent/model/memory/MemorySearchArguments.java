package com.dataagent.model.memory;

import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import org.springframework.ai.tool.annotation.ToolParam;

public record MemorySearchArguments(
        @ToolParam(description = "从当前用户已有标签中原样选择一个或多个，命中任一标签即可。")
        @ArraySchema(minItems = 1, schema = @Schema(pattern = "\\S"))
        List<String> tags) {}
