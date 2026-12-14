package com.dataagent.runtime.plan;

import com.dataagent.model.plan.*;
import java.util.List;
import org.junit.jupiter.api.Test;

import static com.dataagent.model.plan.TodoStatus.*;
import static org.junit.jupiter.api.Assertions.*;

class PlanRulesTest {
    private final PlanTodo current = new PlanTodo("t1", "核对", IN_PROGRESS, null);
    private final PlanTodo pending = new PlanTodo("t2", "修改", PENDING, null);
    private final PlanTodo done = new PlanTodo("t1", "核对", COMPLETED, "已核实");
    private final PlanTodo second = new PlanTodo("t2", "修改", IN_PROGRESS, null);
    private final ExecutionPlan first = PlanRules.update(null,
            new WriteTodosArguments(null, "建模", List.of(current, pending)), "r1");

    private ExecutionPlan update(ExecutionPlan plan, PlanTodo... items) {
        return PlanRules.update(plan, new WriteTodosArguments(plan.planId(), null, List.of(items)), "r2");
    }

    @Test void replansByStableId() {
        PlanTodo added = new PlanTodo("t3", "提问", IN_PROGRESS, null);
        ExecutionPlan next = update(first, done, added, pending);
        assertEquals(List.of("t1", "t3", "t2"), next.todos().stream().map(PlanTodo::id).toList());
        assertEquals(2L, next.version());
        assertEquals("plan-r1", next.planId());
        assertEquals("r1", next.originRunId());
        assertEquals(PlanStatus.RUNNING, update(first, second, new PlanTodo("t1", "核对", PENDING, "等待资料")).status());
    }

    @Test void rejectsIllegalEdits() {
        for (List<PlanTodo> todos : List.of(List.<PlanTodo>of(), List.of(current, current),
                List.of(current, second), List.of(current), List.of(current, new PlanTodo("t2","修改", COMPLETED,"完成")),
                List.of(done, pending), List.of(done, new PlanTodo("t2", "修改", SKIPPED, "")))) {
            assertThrows(IllegalArgumentException.class, () -> PlanRules.update(first,
                    new WriteTodosArguments(first.planId(), null, todos), "r1"));
        }
        assertThrows(IllegalArgumentException.class, () -> PlanRules.update(first,
                new WriteTodosArguments("other", null, first.todos()), "r1"));
        assertThrows(IllegalArgumentException.class, () -> update(update(first, done, second), current, pending));
        assertThrows(IllegalArgumentException.class, () -> PlanRules.finish(first));
    }

    @Test void keepsIdentityAcrossHolds() {
        ExecutionPlan waiting = PlanRules.pause(first, "r2");
        assertEquals("r2", waiting.waitingRunId());
        assertEquals(PlanStatus.WAITING_USER, waiting.status());
        ExecutionPlan resumed = PlanRules.resume(waiting, 7L);
        assertEquals(8L, resumed.version());
        assertNull(resumed.waitingRunId());
        assertEquals(first.todos(), resumed.todos());
    }

    @Test void finishesWithActualOutcome() {
        ExecutionPlan finished = update(update(first, done, second), done, new PlanTodo("t2", "修改", COMPLETED, "已改"));
        assertEquals(PlanStatus.FINALIZING, finished.status());
        assertEquals(PlanStatus.COMPLETED, PlanRules.finish(finished).status());
        assertEquals(PlanStatus.PARTIAL, PlanRules.finish(update(first, done, new PlanTodo("t2", "修改", SKIPPED, "取消"))).status());
        assertEquals(PlanStatus.BLOCKED, PlanRules.finish(update(first, new PlanTodo("t1", "核对", BLOCKED, "缺权限"), pending)).status());
        assertEquals(first.todos(), PlanRules.stop(first).todos());
    }
}
