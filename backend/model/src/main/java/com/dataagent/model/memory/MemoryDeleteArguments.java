package com.dataagent.model.memory;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.UUID;
import org.springframework.ai.tool.annotation.ToolParam;

public record MemoryDeleteArguments(
        @ToolParam(description = "要删除的记忆 ID，取自 memory_search 的查询结果。")
        @Schema(format = "uuid")
        UUID id) {}
