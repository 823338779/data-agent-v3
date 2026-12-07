package com.dataagent.runtime.agent;

import com.dataagent.runtime.agent.hook.Hook;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** 每轮模型调用前后读取工作状态，返回需要合并的更新。 */
public abstract class ModelHook implements Hook {
    public CompletableFuture<Map<String, Object>> beforeModel(OverAllState state, RunnableConfig config) {
        return CompletableFuture.completedFuture(Map.of());
    }

    public CompletableFuture<Map<String, Object>> afterModel(OverAllState state, RunnableConfig config) {
        return CompletableFuture.completedFuture(Map.of());
    }
}
