package com.dataagent.model.workflow;

/** 一次节点访问的公开进度。暂停后沿用 visitId，沿回边重新进入时分配新的 visitId。 */
public record WorkflowNodeProgress(String instanceId, String workflowName, String nodeId, String visitId,
        WorkflowNodeStatus status, String output) {
    public WorkflowNodeProgress withStatus(WorkflowNodeStatus status, String output) {
        return new WorkflowNodeProgress(instanceId, workflowName, nodeId, visitId, status, output);
    }
}
