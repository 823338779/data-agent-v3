package com.dataagent.runtime.agent;

import com.dataagent.model.workflow.WorkflowPauseCommit;
import com.dataagent.model.workflow.WorkflowSnapshot;

/** 维护单次 Run 内工作流从领取、推进到延迟提交暂停的阶段状态。 */
public final class RunWorkflowTrack {
    /** 受理时领取、待本次 Run 恢复的工作流快照；范围校验失败时归还待答。 */
    private WorkflowSnapshot claimed;
    /** 当前正在 WorkflowRunner 驱动期内执行的活动快照。 */
    private WorkflowSnapshot active;
    /** 工作流暂停后等待随 finishCompleted 同一事务提交的快照变更。 */
    private WorkflowPauseCommit pendingPause;

    public RunWorkflowTrack(WorkflowSnapshot claimed) {
        this.claimed = claimed;
    }

    public boolean inWorkflow() {
        return active != null;
    }

    public WorkflowSnapshot active() {
        return active;
    }

    public WorkflowSnapshot claimed() {
        return claimed;
    }

    public WorkflowSnapshot requireClaimed(String instanceId) {
        if (claimed == null || !claimed.instanceId().equals(instanceId)) {
            throw new IllegalStateException("未找到待恢复的工作流实例：" + instanceId);
        }
        return claimed;
    }

    public void clearClaimed() {
        claimed = null;
    }

    public void enter(WorkflowSnapshot snapshot) {
        active = snapshot;
    }

    public void advance(WorkflowSnapshot saved) {
        active = saved;
    }

    public void exit() {
        active = null;
    }

    public void recordPause(WorkflowPauseCommit pause) {
        pendingPause = pause;
    }

    public WorkflowPauseCommit pendingPause() {
        return pendingPause;
    }
}
