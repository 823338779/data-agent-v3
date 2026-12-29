package com.dataagent.model.workflow;

/** 工作流单次驱动（start 或 resume）的结果：中途暂停等待用户，或到达终点产出最终结果。 */
public record WorkflowExecutionResult(String workflowInstanceId, String result) {

    public static WorkflowExecutionResult paused(String workflowInstanceId) {
        return new WorkflowExecutionResult(workflowInstanceId, null);
    }

    public static WorkflowExecutionResult completed(String result) {
        return new WorkflowExecutionResult(null, result);
    }

    public boolean isPaused() {
        return workflowInstanceId != null;
    }
}
