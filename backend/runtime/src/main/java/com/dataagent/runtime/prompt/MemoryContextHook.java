package com.dataagent.runtime.prompt;

import com.dataagent.model.agent.AgentRunContext;
import com.dataagent.persistence.service.UserMemoryService;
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
public final class MemoryContextHook implements Hook {
    private final UserMemoryService userMemoryService;

    @Override
    public void beforeAgent(AgentRunContext context) {
        for (ToolCallback tool : context.tools().values()) {
            if (tool instanceof MemoryTool<?, ?> memory) memory.bind(context.identity().userId());
        }
    }

    @Override
    public void beforeModel(AgentRunContext context, ToolCallingChatOptions options) {
        List<String> tags = null;
        for (ToolCallback tool : options.getToolCallbacks()) {
            if (!(tool instanceof MemoryTool<?, ?> memory) || !memory.hasTagsParameter()) continue;
            if (tags == null) {
                tags = userMemoryService.listTags(context.identity().userId());
            }
            memory.refreshTags(tags);
        }
    }
}
