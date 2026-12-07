package com.dataagent.runtime.agent.hook;

import com.dataagent.runtime.agent.OverAllState;
import com.dataagent.runtime.agent.RunnableConfig;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** 一次 Agent 运行的入口和出口；每次正常运行各执行一次。 */
public abstract class AgentHook implements Hook {
    public CompletableFuture<Map<String, Object>> beforeAgent(OverAllState state, RunnableConfig config) {
        return CompletableFuture.completedFuture(Map.of());
    }

    public CompletableFuture<Map<String, Object>> afterAgent(OverAllState state, RunnableConfig config) {
        return CompletableFuture.completedFuture(Map.of());
    }
}
