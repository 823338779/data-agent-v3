package com.dataagent.model.persistence;

import com.dataagent.model.workflow.WorkflowBinding;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 受理新提问后的执行上下文，供 Agent 组装本次模型输入。 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class RunStartContext {
    /** 本次新登记的运行 ID，后续写入均关联此 ID。 */
    private String runId;
    /** 最近成功调用的完整工作状态，本轮提问由 Agent 追加。 */
    private CheckpointState checkpointState;
    /** 已恢复 checkpoint 时沿用快照中的系统指令。 */
    private boolean checkpointRestored;
    private WorkflowBinding workflowBinding;

    public RunStartContext(String runId, CheckpointState checkpointState, boolean checkpointRestored) {
        this(runId, checkpointState, checkpointRestored, null);
    }
}
