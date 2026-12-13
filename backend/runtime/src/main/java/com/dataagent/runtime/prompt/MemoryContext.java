package com.dataagent.runtime.prompt;

import com.dataagent.model.agent.AgentRunContext;
import com.dataagent.runtime.hook.Hook;
import com.dataagent.tool.memory.MemoryTool;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.core.annotation.Order;

/** 每次访问绑定可信身份和工作流范围，每次模型调用前读取当前账号的完整标签。 */
@Order(-100)
public final class MemoryContext implements Hook {
    @Override
    public void beforeAgent(AgentRunContext context) {
        if (context.tools().get(MemoryTool.NAME) instanceof MemoryTool memory) {
            memory.bind(context.identity().userId(), context.inWorkflow());
        }
    }

    @Override
    public void beforeModel(AgentRunContext context, ToolCallingChatOptions options) {
        if (context.tools().get(MemoryTool.NAME) instanceof MemoryTool memory) {
            memory.refreshTags();
        }
    }
}
