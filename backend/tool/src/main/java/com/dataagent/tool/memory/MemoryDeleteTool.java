package com.dataagent.tool.memory;

import com.dataagent.model.memory.MemoryChange;
import com.dataagent.model.memory.MemoryDeleteArguments;
import com.dataagent.model.memory.MemorySnapshot;
import com.dataagent.model.tool.AwaitUserInputResult;
import com.dataagent.persistence.service.UserMemoryService;
import java.util.Set;
import org.springframework.ai.chat.model.ToolContext;

public final class MemoryDeleteTool extends MemoryTool<MemoryDeleteArguments, AwaitUserInputResult> {
    public static final String NAME = "memory_delete";
    private static final String DESCRIPTION = """
            申请删除一条长期记忆。先按已有标签用 memory_search 查询，使用返回的目标 id。
            禁止编造 ID，目标不明确时先澄清。每条删除都需用户确认，收到成功回执后才能声称已删除。
            取消后不要自动重提。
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
    public AwaitUserInputResult execute(MemoryDeleteArguments input, ToolContext context) {
        String callId = toolCallId(context);
        MemorySnapshot before = find(input.id());
        return confirm(callId, new MemoryChange("delete", before, null), "confirmMemoryDelete",
                "是否删除这条长期记忆？\n" + original(before));
    }
}
