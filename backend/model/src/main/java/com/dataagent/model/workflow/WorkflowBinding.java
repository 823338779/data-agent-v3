package com.dataagent.model.workflow;

/** 当前 Run 已领取的工作流及其乐观锁版本。 */
public record WorkflowBinding(String workflowInstanceId, long instanceVersion, WorkflowSnapshot snapshot) {
}
