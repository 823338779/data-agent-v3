package com.dataagent.runtime.hook;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

import com.dataagent.runtime.agent.OverAllState;
import com.dataagent.runtime.agent.RunnableConfig;

/** 一次 Agent 运行的入口和出口；每次正常运行各执行一次。 */
public abstract class AgentHook implements Hook {
    /** 开始本次 Agent 运行时调用。 */
    public CompletableFuture<Map<String, Object>> beforeAgent(OverAllState state, RunnableConfig config) {
        return CompletableFuture.completedFuture(Map.of());
    }

    /** 本次 Agent 正常完成时调用。 */
    public CompletableFuture<Map<String, Object>> afterAgent(OverAllState state, RunnableConfig config) {
        return CompletableFuture.completedFuture(Map.of());
    }
}
