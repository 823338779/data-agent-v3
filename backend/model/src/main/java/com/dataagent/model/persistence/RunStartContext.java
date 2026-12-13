package com.dataagent.model.persistence;

import com.dataagent.model.agent.AgentState;
import com.dataagent.model.workflow.WorkflowSnapshot;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/** 受理新提问后的执行上下文，供 Agent 组装本次模型输入。 */
@Getter
@RequiredArgsConstructor
public class RunStartContext {
    /** 本次新登记的运行 ID，后续写入均关联此 ID。 */
    private final String runId;
    /** 无历史快照时为空，已有快照即使消息为空也不再插入系统指令。 */
    private final AgentState chatState;
    private final WorkflowSnapshot workflow;
}
