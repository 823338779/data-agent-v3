package com.dataagent.runtime.agent;

import com.dataagent.model.workflow.WorkflowPauseCommit;
import com.dataagent.model.workflow.WorkflowSnapshot;

/** 维护单次 Run 内工作流从领取、推进到延迟提交暂停的阶段状态。 */
public final class RunWorkflowTrack {
    /** 受理时领取、待本次 Run 恢复的工作流快照；范围校验失败时归还待答。 */
    private WorkflowSnapshot claimedForResume;
    /** 当前正在 WorkflowRunner 驱动期内执行的活动快照。 */
    private WorkflowSnapshot runningSnapshot;
    /** 工作流暂停后等待随 finishCompleted 同一事务提交的快照变更。 */
    private WorkflowPauseCommit pendingPauseCommit;

    public RunWorkflowTrack(WorkflowSnapshot claimedForResume) {
        this.claimedForResume = claimedForResume;
    }

    public boolean inWorkflow() {
        return runningSnapshot != null;
    }

    public WorkflowSnapshot runningSnapshot() {
        return runningSnapshot;
    }

    public WorkflowSnapshot claimedForResume() {
        return claimedForResume;
    }

    public WorkflowSnapshot requireClaimedForResume(String instanceId) {
        if (claimedForResume == null || !claimedForResume.instanceId().equals(instanceId)) {
            throw new IllegalStateException("未找到待恢复的工作流实例：" + instanceId);
        }
        return claimedForResume;
    }

    public void clearClaimedForResume() {
        claimedForResume = null;
    }

    public void enter(WorkflowSnapshot snapshot) {
        runningSnapshot = snapshot;
    }

    public void advance(WorkflowSnapshot saved) {
        runningSnapshot = saved;
    }

    public void exit() {
        runningSnapshot = null;
    }

    public void recordPause(WorkflowPauseCommit pause) {
        pendingPauseCommit = pause;
    }

    public WorkflowPauseCommit pendingPauseCommit() {
        return pendingPauseCommit;
    }
}
