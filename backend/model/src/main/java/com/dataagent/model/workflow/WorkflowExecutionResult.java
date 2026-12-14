package com.dataagent.model.workflow;

import com.dataagent.model.chat.PendingQuestion;

/** 工作流单次驱动（start 或 resume）的结果：中途暂停等待用户，或到达终点产出最终结果。 */
public record WorkflowExecutionResult(String workflowInstanceId, PendingQuestion pendingQuestion, String result) {

    public static WorkflowExecutionResult paused(String workflowInstanceId, PendingQuestion pendingQuestion) {
        return new WorkflowExecutionResult(workflowInstanceId, pendingQuestion, null);
    }

    public static WorkflowExecutionResult completed(String result) {
        return new WorkflowExecutionResult(null, null, result);
    }

    public boolean isPaused() {
        return pendingQuestion != null;
    }
}
