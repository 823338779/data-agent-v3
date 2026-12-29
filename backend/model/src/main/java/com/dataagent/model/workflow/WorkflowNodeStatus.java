package com.dataagent.model.workflow;

public enum WorkflowNodeStatus {
    RUNNING, WAITING, COMPLETED, STOPPED, FAILED, ITERATION_LIMIT, INTERRUPTED,
    /** 旧会话只保留了最后一份业务结果，没有节点执行事件。 */
    RECORDED
}
