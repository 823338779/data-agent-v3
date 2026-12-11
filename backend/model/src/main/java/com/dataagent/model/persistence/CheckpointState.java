package com.dataagent.model.persistence;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 可恢复的 Agent 状态。运行时从 executionState 恢复执行，不解释 businessData 的键。 */
public record CheckpointState(AgentExecutionState executionState, Map<String, Object> businessData) {
    public CheckpointState {
        businessData = Collections.unmodifiableMap(new LinkedHashMap<>(businessData));
    }

    public static CheckpointState empty() {
        return new CheckpointState(new AgentExecutionState(List.of(), null), Map.of());
    }
}
