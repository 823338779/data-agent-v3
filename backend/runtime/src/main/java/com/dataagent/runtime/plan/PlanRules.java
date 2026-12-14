package com.dataagent.runtime.plan;

import com.dataagent.model.plan.ExecutionPlan;
import com.dataagent.model.plan.PlanStatus;
import com.dataagent.model.plan.PlanTodo;
import com.dataagent.model.plan.WriteTodosArguments;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.springframework.util.Assert;

import static com.dataagent.model.plan.TodoStatus.*;

public final class PlanRules {
    private PlanRules() {}

    public static ExecutionPlan update(ExecutionPlan current, WriteTodosArguments change, String runId) {
        Map<String, PlanTodo> remaining = new HashMap<>();
        if (current == null) {
            Assert.isNull(change.planId(), "创建时不传 planId");
            Assert.hasText(change.goal(), "需要计划目标");
        } else {
            Assert.isTrue(current.status() == PlanStatus.RUNNING && current.planId().equals(change.planId()), "请更新当前运行中的计划");
            Assert.isNull(change.goal(), "更新时保留原目标，不传 goal");
            current.todos().forEach(item -> remaining.put(item.id(), item));
        }
        Set<String> ids = new HashSet<>();
        int active = 0;
        boolean pending = false;
        boolean blocked = false;
        for (PlanTodo item : change.todos()) {
            Assert.hasText(item.id(), "步骤 ID 不能为空");
            Assert.isTrue(ids.add(item.id()), "步骤 ID 重复");
            Assert.hasText(item.title(), "步骤标题不能为空");
            Assert.notNull(item.status(), "请指定步骤状态");
            checkChange(remaining.remove(item.id()), item);
            if (item.status() == IN_PROGRESS) active++;
            pending |= item.status() == PENDING;
            blocked |= item.status() == BLOCKED;
        }
        Assert.isTrue(remaining.isEmpty(), "不能删除步骤，请注明跳过原因");
        Assert.isTrue(!ids.isEmpty() && (blocked ? active == 0 : active == 1 || active == 0 && !pending),
                "执行中须恰有一个进行中项，受阻时不得开始新项");
        if (current == null) {
            return new ExecutionPlan("plan-" + runId, runId, 1, change.goal(), PlanStatus.RUNNING, null, change.todos());
        }
        return new ExecutionPlan(current.planId(), current.originRunId(), current.version() + 1, current.goal(),
                active == 0 ? PlanStatus.FINALIZING : PlanStatus.RUNNING, null, change.todos());
    }

    private static void checkChange(PlanTodo before, PlanTodo item) {
        if (before == null) {
            Assert.isTrue(item.status() == PENDING || item.status() == IN_PROGRESS, "新增步骤只能待处理或进行中");
            return;
        }
        if (before.status() == COMPLETED || before.status() == SKIPPED) {
            Assert.isTrue(before.equals(item), "已结束步骤不可修改，返工请新增步骤");
            return;
        }
        if (before.status() == PENDING) {
            Assert.isTrue(item.status() != COMPLETED && item.status() != BLOCKED, "只能完成或阻塞当前项");
        } else {
            Assert.isTrue(before.title().equals(item.title()), "不得替换当前步骤的目标");
        }
        if (item.status() != IN_PROGRESS && item.status() != before.status()) {
            Assert.hasText(item.note(), "请填写步骤产出或变更原因");
        }
    }

    public static ExecutionPlan pause(ExecutionPlan plan, String waitingRunId) {
        Assert.isTrue(plan.status() == PlanStatus.RUNNING, "只有运行中的计划可以暂停");
        return next(plan, plan.version(), PlanStatus.WAITING_USER, waitingRunId);
    }

    public static ExecutionPlan resume(ExecutionPlan waiting, long latestVersion) {
        Assert.isTrue(waiting.status() == PlanStatus.WAITING_USER, "只能恢复待答计划");
        return next(waiting, latestVersion, PlanStatus.RUNNING, null);
    }

    public static ExecutionPlan finish(ExecutionPlan plan) {
        Assert.isTrue(plan.status() == PlanStatus.FINALIZING, "计划尚未收尾");
        PlanStatus status = PlanStatus.COMPLETED;
        for (PlanTodo item : plan.todos()) {
            if (item.status() == SKIPPED) status = PlanStatus.PARTIAL;
            if (item.status() == BLOCKED) return next(plan, plan.version(), PlanStatus.BLOCKED, null);
        }
        return next(plan, plan.version(), status, null);
    }

    public static ExecutionPlan stop(ExecutionPlan plan) {
        return next(plan, plan.version(), PlanStatus.STOPPED, null);
    }

    private static ExecutionPlan next(ExecutionPlan plan, long version, PlanStatus status, String waiting) {
        return new ExecutionPlan(plan.planId(), plan.originRunId(), version + 1, plan.goal(), status, waiting, plan.todos());
    }
}
