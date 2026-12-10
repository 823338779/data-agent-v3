package com.dataagent.runtime.hook;

import com.dataagent.model.agent.AgentRunContext;
import com.dataagent.runtime.agent.AgentState;
import org.springframework.ai.model.tool.ToolCallingChatOptions;

/** 每轮模型调用前后同步读写工作状态。 */
public interface ModelHook extends Hook {
    /** 每轮调用模型前执行。 */
    default void beforeModel(AgentState state, ToolCallingChatOptions options, AgentRunContext context) {}

    /** 每轮模型回复写入工作状态后执行。 */
    default void afterModel(AgentState state, ToolCallingChatOptions options, AgentRunContext context) {}
}
