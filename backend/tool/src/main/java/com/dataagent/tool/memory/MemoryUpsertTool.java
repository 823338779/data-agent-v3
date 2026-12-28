package com.dataagent.tool.memory;

import com.dataagent.model.memory.MemoryItem;
import com.dataagent.model.memory.MemorySnapshot;
import com.dataagent.model.memory.MemoryUpsertArguments;
import com.dataagent.model.memory.MemoryWriteResponse;
import com.dataagent.persistence.service.UserMemoryPersistenceService;
import java.util.Set;
import java.util.UUID;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

@Component
@Scope(ConfigurableBeanFactory.SCOPE_PROTOTYPE)
public final class MemoryUpsertTool extends MemoryTool<MemoryUpsertArguments, MemoryWriteResponse> {
    public static final String NAME = "memory_upsert";
    private static final String DESCRIPTION = """
            新增或修改当前用户的一条长期记忆，返回状态和记忆 ID。
            """;

    public MemoryUpsertTool(UserMemoryPersistenceService userMemoryService) {
        super(userMemoryService, NAME, DESCRIPTION, MemoryUpsertArguments.class);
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
        UUID userId = userId(context);
        if (input.id() == null) {
            MemoryItem item = new MemoryItem(UUID.randomUUID(), input.content(), input.tags());
            userMemoryService.insert(userId, item);
            return new MemoryWriteResponse("created", item.id());
        }
        MemorySnapshot before = find(userId, input.id());
        MemoryItem item = new MemoryItem(input.id(), input.content(), input.tags());
        boolean updated = userMemoryService.replace(userId, item, before.version());
        return new MemoryWriteResponse(updated ? "updated" : "conflict", item.id());
    }
}
