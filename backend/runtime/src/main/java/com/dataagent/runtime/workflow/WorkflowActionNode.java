package com.dataagent.runtime.workflow;

import java.util.function.Consumer;

/** 纯同步执行的业务代码节点，执行完成后直接按出边进入下一节点。 */
public record WorkflowActionNode(Consumer<WorkflowNodeContext> action) implements WorkflowNode {
}
