package com.dataagent.model.workflow;

/** 工作流单次驱动（start 或 resume）的结果：中途暂停返回待提交快照对，或到达终点产出最终结果。 */
public record WorkflowExecutionResult(WorkflowPauseCommit pauseCommit, String result) {

    public static WorkflowExecutionResult paused(WorkflowPauseCommit pauseCommit) {
        return new WorkflowExecutionResult(pauseCommit, null);
    }

    public static WorkflowExecutionResult completed(String result) {
        return new WorkflowExecutionResult(null, result);
    }

    public boolean isPaused() {
        return pauseCommit != null;
    }

    public String workflowInstanceId() {
        return pauseCommit == null ? null : pauseCommit.next().instanceId();
    }
}
