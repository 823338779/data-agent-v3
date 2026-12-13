package com.dataagent.model.memory;

import com.dataagent.model.tool.ToolArgumentPatterns;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import java.util.UUID;
import org.springframework.ai.tool.annotation.ToolParam;

public record MemoryUpsertArguments(
        @ToolParam(required = false, description = "省略时新增，修改时填写 memory_search 返回的记忆 ID。")
        @Schema(format = "uuid")
        UUID id,
        @ToolParam(description = "完整的记忆正文。仅修改标签时保留原文。")
        @Schema(pattern = ToolArgumentPatterns.NON_BLANK)
        String content,
        @ToolParam(description = "完整的标签列表，至少一个。优先复用已有标签，也可以新增标签。")
        @ArraySchema(minItems = 1, schema = @Schema(pattern = ToolArgumentPatterns.NON_BLANK))
        List<String> tags) {}
