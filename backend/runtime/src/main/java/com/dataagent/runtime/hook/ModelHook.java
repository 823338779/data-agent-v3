package com.dataagent.runtime.hook;

import com.dataagent.model.agent.AgentRunContext;
import com.dataagent.runtime.agent.AgentState;
import org.springframework.ai.model.tool.ToolCallingChatOptions;

/** 每轮模型调用前后同步读写工作状态。 */
public interface ModelHook extends Hook {
    /** 每轮调用模型前执行，可用于上下文摘要压缩或动态调整工作状态。 */
    default void beforeModel(AgentState state, ToolCallingChatOptions options, AgentRunContext runContext) {}

    /** 每轮模型回复写入工作状态后执行，可用于检查或改写本轮助手回复。 */
    default void afterModel(AgentState state, AgentRunContext runContext) {}
}
