package com.dataagent.runtime.hook;

import com.dataagent.model.agent.AgentRunContext;
import com.dataagent.runtime.agent.AgentState;

/** 一次 Agent 运行的入口和出口；每次正常运行各执行一次。 */
public interface AgentHook extends Hook {
    /** 开始本次 Agent 运行时调用，可读取或预处理初始工作状态。 */
    default void beforeAgent(AgentState state, AgentRunContext runContext) {}

    /** 本次 Agent 正常完成时调用，可对最终展示消息做后处理或审计。 */
    default void afterAgent(AgentState state, AgentRunContext runContext) {}
}
