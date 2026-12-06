package com.dataagent.app.agent;

import com.dataagent.runtime.agent.ModelHook;
import com.dataagent.runtime.agent.OverAllState;
import com.dataagent.runtime.agent.RunnableConfig;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;

/** 为已有状态回归用例包装具名 ModelHook。 */
public final class TestHooks {
    private TestHooks() {}

    public static ModelHook beforeModel(
            BiFunction<OverAllState, RunnableConfig, CompletableFuture<Map<String, Object>>> callback) {
        return new ModelHook() {
            @Override
            public String getName() { return "test_before_model"; }

            @Override
            public CompletableFuture<Map<String, Object>> beforeModel(OverAllState state, RunnableConfig config) {
                return callback.apply(state, config);
            }
        };
    }
}
