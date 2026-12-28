package com.dataagent.runtime.workflow;

import com.dataagent.runtime.agent.ReactAgent;
import java.util.function.Consumer;

/** 由子 ReAct Agent 驱动的工作流节点，支持内部 ask_user 暂停与恢复。 */
public record WorkflowAgentNode(ReactAgent agent, String instructionTemplate, String outputKey,
        Consumer<WorkflowNodeContext> afterComplete) implements WorkflowNode {
}
