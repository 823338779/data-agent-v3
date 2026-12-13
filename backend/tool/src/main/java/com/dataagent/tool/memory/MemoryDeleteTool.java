package com.dataagent.tool.memory;

import com.dataagent.model.memory.MemoryDeleteArguments;
import com.dataagent.model.memory.MemorySnapshot;
import com.dataagent.model.memory.MemoryWriteResponse;
import com.dataagent.persistence.service.UserMemoryService;
import java.util.Set;
import org.springframework.ai.chat.model.ToolContext;

public final class MemoryDeleteTool extends MemoryTool<MemoryDeleteArguments, MemoryWriteResponse> {
    public static final String NAME = "memory_delete";
    private static final String DESCRIPTION = """
            按 id 删除当前用户的一条长期记忆。返回状态和记忆 ID。
            """;
    private static final String SCHEMA = """
            {"type":"object","additionalProperties":false,"required":["id"],"properties":{"id":{"type":"string","format":"uuid"}}}
            """;

    public MemoryDeleteTool(UserMemoryService userMemoryService) {
        super(userMemoryService, NAME, DESCRIPTION, SCHEMA);
    }

    @Override
    public MemoryDeleteArguments parse(String input) {
        return new MemoryDeleteArguments(id(arguments(input, Set.of("id"))));
    }

    @Override
    public MemoryWriteResponse execute(MemoryDeleteArguments input, ToolContext context) {
        MemorySnapshot before = find(input.id());
        boolean deleted = userMemoryService.softDelete(userId, input.id(), before.version());
        return new MemoryWriteResponse(deleted ? "deleted" : "conflict", input.id());
    }
}
