package com.dataagent.model.agent;

import com.dataagent.model.tool.StartWorkflowResult;

/** 单次 ReAct 循环的退出结果：正常结束（已完成或挂起 ask_user），或向顶层运行时交接启动工作流。 */
public record ReactRunResult(StartWorkflowResult workflowHandoff) {

    public static ReactRunResult finished() {
        return new ReactRunResult(null);
    }

    public static ReactRunResult handoff(StartWorkflowResult workflowHandoff) {
        return new ReactRunResult(workflowHandoff);
    }

    public boolean isWorkflowHandoff() {
        return workflowHandoff != null;
    }
}
