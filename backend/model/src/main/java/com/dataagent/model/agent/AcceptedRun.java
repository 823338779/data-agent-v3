package com.dataagent.model.agent;

import com.dataagent.model.chat.UserAnswer;
import com.dataagent.model.workflow.WorkflowSnapshot;

/** 受理事务提交后的纯数据结果：本次 Run 上下文、恢复出的主对话状态、领取的待恢复工作流快照，以及统一校验过的用户答复。 */
public record AcceptedRun(
        RunContext context,
        AgentLoopState restoredChatState,
        WorkflowSnapshot claimedWorkflow,
        UserAnswer pendingAnswer) {}
