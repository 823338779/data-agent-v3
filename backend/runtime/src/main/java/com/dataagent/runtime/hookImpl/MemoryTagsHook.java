package com.dataagent.runtime.hookImpl;

import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.agent.ReactRunScope;
import com.dataagent.persistence.service.UserMemoryPersistenceService;
import com.dataagent.runtime.agent.RunExecution;
import com.dataagent.runtime.hook.Hook;
import com.dataagent.tool.memory.MemoryTool;
import java.util.List;

import lombok.RequiredArgsConstructor;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/** 同一轮模型调用中，所有记忆工具共用一次目录查询的结果。 */
@Component
@Order(-100)
@RequiredArgsConstructor
public final class MemoryTagsHook implements Hook {
    private final UserMemoryPersistenceService userMemoryService;

    @Override
    public void beforeModel(RunExecution run, AgentLoopState state, ToolCallingChatOptions options, ReactRunScope scope) {
        List<String> tags = null;
        List<ToolCallback> toolCallbacks = options.getToolCallbacks();
        if (toolCallbacks != null) {
            for (ToolCallback tool : toolCallbacks) {
                if (!(tool instanceof MemoryTool<?, ?> memory) || !memory.hasTagsParameter()) continue;
                if (tags == null) {
                    tags = userMemoryService.listTags(run.runContext().identity().userId());
                }
                memory.refreshTags(tags);
            }
        }
    }
}
