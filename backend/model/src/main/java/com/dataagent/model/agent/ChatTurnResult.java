package com.dataagent.model.agent;

import com.dataagent.model.workflow.WorkflowPauseCommit;
import java.util.Objects;

/** 单轮运行在顶层运行时的收尾结果；待答问题直接从快照链表读取，仅工作流暂停时携带版本提交契约。 */
public record ChatTurnResult(WorkflowPauseCommit pauseCommit) {

    public static ChatTurnResult completed() {
        return new ChatTurnResult(null);
    }

    public static ChatTurnResult awaitingWorkflow(WorkflowPauseCommit pauseCommit) {
        return new ChatTurnResult(Objects.requireNonNull(pauseCommit, "工作流暂停提交不能为空"));
    }
}
