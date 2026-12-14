package com.dataagent.runtime.plan;

import com.dataagent.model.agent.AgentState;
import com.dataagent.model.plan.ExecutionPlan;
import com.dataagent.model.plan.PlanFeedback;
import java.util.ArrayList;
import java.util.List;

public final class PlanState {
    private static final String PLAN = "executionPlan";
    private static final String FEEDBACK = "executionPlanFeedback";

    private PlanState() {}

    public static ExecutionPlan current(AgentState state) {
        return (ExecutionPlan) state.getBusinessData().get(PLAN);
    }

    public static void put(AgentState state, ExecutionPlan plan) {
        state.getBusinessData().put(PLAN, plan);
    }

    @SuppressWarnings("unchecked")
    public static List<PlanFeedback> feedback(AgentState state) {
        return (List<PlanFeedback>) state.getBusinessData().getOrDefault(FEEDBACK, List.of());
    }

    public static void remember(AgentState state, PlanFeedback item) {
        List<PlanFeedback> decisions = new ArrayList<>(feedback(state));
        decisions.add(item);
        state.getBusinessData().put(FEEDBACK, List.copyOf(decisions));
    }

    public static void clearFeedback(AgentState state) {
        state.getBusinessData().remove(FEEDBACK);
    }

    public static void clear(AgentState state) {
        state.getBusinessData().remove(PLAN);
        clearFeedback(state);
    }
}
