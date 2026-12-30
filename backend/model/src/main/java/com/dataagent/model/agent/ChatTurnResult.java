package com.dataagent.model.agent;

import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.workflow.WorkflowPauseCommit;

/** 单轮运行在顶层运行时的统一收尾结果：普通完成、主对话待答或工作流暂停。 */
public record ChatTurnResult(PendingQuestion pendingQuestion, WorkflowPauseCommit pauseCommit) {

    public static ChatTurnResult completed() {
        return new ChatTurnResult(null, null);
    }

    public static ChatTurnResult awaitingChat(PendingQuestion question) {
        return new ChatTurnResult(question, null);
    }

    public static ChatTurnResult awaitingWorkflow(WorkflowPauseCommit pauseCommit) {
        return new ChatTurnResult(pauseCommit.next().pendingQuestion(), pauseCommit);
    }
}
