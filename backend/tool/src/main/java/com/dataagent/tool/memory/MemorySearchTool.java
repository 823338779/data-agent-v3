package com.dataagent.tool.memory;

import com.dataagent.model.memory.MemoryReader;
import com.dataagent.model.memory.MemorySearchResponse;
import com.dataagent.model.tool.ToolReceiptResult;
import java.util.List;
import java.util.Set;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;

public final class MemorySearchTool extends MemoryTool {
    public static final String NAME = "memory_search";
    private static final String DESCRIPTION = """
            按标签查询当前用户跨会话的长期记忆。涉及已保存的偏好或业务约定时，先查询再使用相关结果。
            从目录原样选择一个或多个标签，命中任一标签即可。不要猜测已有标签。返回每条记忆的 ID、正文与标签。
            """;
    private static final String SCHEMA = """
            {"type":"object","additionalProperties":false,"required":["tags"],"properties":{"tags":%s}}
            """.formatted(TAGS);

    public MemorySearchTool(MemoryReader reader) {
        super(reader, NAME, DESCRIPTION, SCHEMA);
    }

    @Override
    public ToolReceiptResult execute(ToolCall call) {
        List<String> requested = tags(arguments(call.arguments(), Set.of("tags")));
        MemorySearchResponse response = new MemorySearchResponse(reader.search(userId, requested));
        return new ToolReceiptResult(ToolResultPart.of(new ToolResponseMessage.ToolResponse(call.id(), NAME,
                JSON.writeValueAsString(response))));
    }
}
