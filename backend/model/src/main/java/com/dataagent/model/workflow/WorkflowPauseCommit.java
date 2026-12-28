package com.dataagent.model.workflow;

/** 工作流暂停后等待随主对话终态同一事务提交的快照变更。 */
public record WorkflowPauseCommit(WorkflowSnapshot current, WorkflowSnapshot next) {
}
