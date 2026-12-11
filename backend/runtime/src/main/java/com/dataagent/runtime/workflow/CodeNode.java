package com.dataagent.runtime.workflow;

import com.dataagent.model.workflow.WorkflowRunContext;
import java.util.function.Consumer;

/** 普通代码节点：直接操作节点上下文读写业务数据、调用工具或向人工提问。 */
public record CodeNode(Consumer<WorkflowNodeContext> action) implements WorkflowNode {
    @Override
    public void execute(WorkflowNodeContext nodeContext, WorkflowRunContext runContext) {
        action.accept(nodeContext);
    }
}
