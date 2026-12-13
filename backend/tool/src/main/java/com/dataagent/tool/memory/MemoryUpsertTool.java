package com.dataagent.tool.memory;

import com.dataagent.model.memory.MemoryChange;
import com.dataagent.model.memory.MemoryItem;
import com.dataagent.model.memory.MemorySnapshot;
import com.dataagent.model.memory.MemoryUpsertArguments;
import com.dataagent.model.tool.AwaitUserInputResult;
import com.dataagent.persistence.service.UserMemoryService;
import java.util.Set;
import java.util.UUID;
import org.springframework.ai.chat.model.ToolContext;
import tools.jackson.databind.JsonNode;

public final class MemoryUpsertTool extends MemoryTool<MemoryUpsertArguments, AwaitUserInputResult> {
    public static final String NAME = "memory_upsert";
    private static final String DESCRIPTION = """
            申请新增或修改一条长期记忆。主动识别长期有效的偏好、约定和用户明确要求记住的信息。
            不要保存临时条件、单次查询结果或推测。有相关标签时先用 memory_search 查询。
            独立新事项省略 id。修改已有事项使用查询返回的 id，替换完整正文与标签。仅改标签时保留原文。
            至少一个标签，优先复用已有标签，必要时可提出新标签。禁止编造 ID，目标不明确时先澄清。
            每条申请都需用户确认，收到成功回执后才能声称已保存。取消后不要自动重提。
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
    public AwaitUserInputResult execute(MemoryUpsertArguments input, ToolContext context) {
        String callId = toolCallId(context);
        if (input.id() == null) {
            MemoryItem created = new MemoryItem(UUID.randomUUID(), input.content(), input.tags());
            return confirm(callId, new MemoryChange("create", null, created), "confirmMemoryCreate",
                    "是否新增这条长期记忆？\n" + preview("", created));
        }
        MemorySnapshot before = find(input.id());
        MemoryItem updated = new MemoryItem(input.id(), input.content(), input.tags());
        return confirm(callId, new MemoryChange("update", before, updated), "confirmMemoryUpdate",
                "是否修改这条长期记忆？\n" + original(before) + "\n" + preview("新", updated));
    }
}
