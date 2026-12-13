package com.dataagent.runtime.prompt;

import com.dataagent.model.agent.AgentRunContext;
import com.dataagent.model.memory.MemoryReader;
import com.dataagent.runtime.hook.Hook;
import com.dataagent.tool.memory.MemoryTool;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.core.annotation.Order;

/** 同一轮模型调用中，所有记忆工具共用一次目录查询的结果。 */
@Order(-100)
@RequiredArgsConstructor
public final class MemoryContext implements Hook {
    private final MemoryReader reader;

    @Override
    public void beforeAgent(AgentRunContext context) {
        for (ToolCallback tool : context.tools().values()) {
            if (tool instanceof MemoryTool memory) memory.bind(context.identity().userId());
        }
    }

    @Override
    public void beforeModel(AgentRunContext context, ToolCallingChatOptions options) {
        List<MemoryTool> tools = options.getToolCallbacks().stream().filter(MemoryTool.class::isInstance)
                .map(MemoryTool.class::cast).toList();
        if (tools.isEmpty()) return;
        List<String> tags = reader.listTags(context.identity().userId());
        tools.forEach(tool -> tool.refreshTags(tags));
    }
}
