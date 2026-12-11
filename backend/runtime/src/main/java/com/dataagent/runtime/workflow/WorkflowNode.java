package com.dataagent.runtime.workflow;
import com.dataagent.model.workflow.WorkflowRunContext;


/** 工作流图中的节点定义：区分普通代码节点与 ReAct Agent 节点，统一通过 {@link #execute} 驱动。 */
public sealed interface WorkflowNode permits CodeNode, ReactAgentNode {

    /** 在当前节点访问上下文中执行节点逻辑。 */
    void execute(WorkflowNodeContext nodeContext, WorkflowRunContext runContext);

}
