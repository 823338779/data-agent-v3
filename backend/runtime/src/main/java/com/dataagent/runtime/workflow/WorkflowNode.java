package com.dataagent.runtime.workflow;

/** 工作流图中的结构化节点契约：明确区分动作节点、人工交互节点与子 Agent 节点。 */
public sealed interface WorkflowNode permits WorkflowAgentNode, WorkflowHumanNode, WorkflowActionNode {
}
