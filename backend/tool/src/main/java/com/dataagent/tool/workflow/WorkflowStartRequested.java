package com.dataagent.tool.workflow;

import com.dataagent.tool.chat.ToolControlSignal;

/** 已验证的工作流选择，由运行时绑定并启动。 */
public final class WorkflowStartRequested extends ToolControlSignal {
    private final StartWorkflowTool.Selection selection;

    WorkflowStartRequested(StartWorkflowTool.Selection selection) {
        super(selection.workflow());
        this.selection = selection;
    }

    public StartWorkflowTool.Selection selection() {
        return selection;
    }
}
