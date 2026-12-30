package com.dataagent.model.agent;

import com.dataagent.model.workflow.WorkflowSnapshot;

/** ReAct 循环当前所属的只读执行作用域：主对话根层或工作流子节点访问。 */
public record ReactRunScope(String workflowName, String nodeVisitId) {

    public static ReactRunScope root() {
        return new ReactRunScope(null, null);
    }

    public static ReactRunScope workflowNode(WorkflowSnapshot snapshot) {
        return new ReactRunScope(snapshot.workflowName(), snapshot.nodeVisitId());
    }

    public boolean isRoot() {
        return workflowName == null;
    }

    public boolean inWorkflow() {
        return workflowName != null;
    }
}
