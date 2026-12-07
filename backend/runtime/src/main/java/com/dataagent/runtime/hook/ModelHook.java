package com.dataagent.runtime.hook;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

import com.dataagent.runtime.agent.OverAllState;
import com.dataagent.runtime.agent.RunnableConfig;

/** 每轮模型调用前后读取工作状态，返回需要合并的更新。 */
public abstract class ModelHook implements Hook {
    /** 每轮调用模型前执行。 */
    public CompletableFuture<Map<String, Object>> beforeModel(OverAllState state, RunnableConfig config) {
        return CompletableFuture.completedFuture(Map.of());
    }

    /** 每轮模型回复写入工作状态后执行。 */
    public CompletableFuture<Map<String, Object>> afterModel(OverAllState state, RunnableConfig config) {
        return CompletableFuture.completedFuture(Map.of());
    }
}
