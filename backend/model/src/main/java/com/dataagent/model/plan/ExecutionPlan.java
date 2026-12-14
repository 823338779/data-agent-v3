package com.dataagent.model.plan;

import java.util.List;

public record ExecutionPlan(String planId, String originRunId, long version, String goal, PlanStatus status,
        String waitingRunId, List<PlanTodo> todos) {
    public ExecutionPlan {
        todos = List.copyOf(todos);
    }
}
