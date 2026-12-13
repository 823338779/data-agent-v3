package com.dataagent.tool.memory;

import com.dataagent.model.memory.MemorySearchArguments;
import com.dataagent.model.memory.MemorySearchResponse;
import com.dataagent.persistence.service.UserMemoryService;
import java.util.Set;
import org.springframework.ai.chat.model.ToolContext;

public final class MemorySearchTool extends MemoryTool<MemorySearchArguments, MemorySearchResponse> {
    public static final String NAME = "memory_search";
    private static final String DESCRIPTION = """
            按标签查询当前用户跨会话的长期记忆。涉及已保存的偏好或业务约定时，先查询再使用相关结果。
            从目录原样选择一个或多个标签，命中任一标签即可。不要猜测已有标签。返回每条记忆的 ID、正文与标签。
            """;
    private static final String SCHEMA = """
            {"type":"object","additionalProperties":false,"required":["tags"],"properties":{"tags":%s}}
            """.formatted(TAGS);

    public MemorySearchTool(UserMemoryService userMemoryService) {
        super(userMemoryService, NAME, DESCRIPTION, SCHEMA);
    }

    @Override
    protected MemorySearchArguments parse(String input) {
        return new MemorySearchArguments(tags(arguments(input, Set.of("tags"))));
    }

    @Override
    public MemorySearchResponse execute(MemorySearchArguments input, ToolContext context) {
        return new MemorySearchResponse(userMemoryService.search(userId, input.tags()));
    }
}
