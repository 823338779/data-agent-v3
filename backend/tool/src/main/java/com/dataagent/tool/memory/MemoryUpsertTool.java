package com.dataagent.tool.memory;

import com.dataagent.model.memory.MemoryItem;
import com.dataagent.model.memory.MemorySnapshot;
import com.dataagent.model.memory.MemoryUpsertArguments;
import com.dataagent.model.memory.MemoryWriteResponse;
import com.dataagent.persistence.service.UserMemoryService;
import java.util.Set;
import java.util.UUID;
import org.springframework.ai.chat.model.ToolContext;
import tools.jackson.databind.JsonNode;

public final class MemoryUpsertTool extends MemoryTool<MemoryUpsertArguments, MemoryWriteResponse> {
    public static final String NAME = "memory_upsert";
    private static final String DESCRIPTION = """
            新增或修改当前用户的一条长期记忆。省略 id 新增，指定已有 id 时完整替换正文和标签。
            content 为非空正文，tags 至少包含一个标签。返回状态和记忆 ID。
            """;
    private static final String SCHEMA = """
            {"type":"object","additionalProperties":false,"required":["content","tags"],
             "properties":{"id":{"type":"string","format":"uuid"},"content":{"type":"string","pattern":"\\\\S"},"tags":%s}}
            """.formatted(TAGS);

    public MemoryUpsertTool(UserMemoryService userMemoryService) {
        super(userMemoryService, NAME, DESCRIPTION, SCHEMA);
    }

    @Override
    public MemoryUpsertArguments parse(String input) {
        JsonNode root = arguments(input, Set.of("id", "content", "tags"));
        UUID id = root.has("id") ? id(root) : null;
        if (!root.path("content").isString() || root.get("content").asString().isBlank()) {
            throw new IllegalArgumentException("记忆内容不能为空");
        }
        return new MemoryUpsertArguments(id, root.get("content").asString(), tags(root));
    }

    @Override
    public MemoryWriteResponse execute(MemoryUpsertArguments input, ToolContext context) {
        if (input.id() == null) {
            MemoryItem item = new MemoryItem(UUID.randomUUID(), input.content(), input.tags());
            userMemoryService.insert(userId, item);
            return new MemoryWriteResponse("created", item.id());
        }
        MemorySnapshot before = find(input.id());
        MemoryItem item = new MemoryItem(input.id(), input.content(), input.tags());
        boolean updated = userMemoryService.replace(userId, item, before.version());
        return new MemoryWriteResponse(updated ? "updated" : "conflict", item.id());
    }
}
