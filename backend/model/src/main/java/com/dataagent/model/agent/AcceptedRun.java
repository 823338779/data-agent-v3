package com.dataagent.model.agent;

/** 受理事务提交后的纯数据结果：本次 Run 上下文，以及作为快照链表头节点的主对话状态。 */
public record AcceptedRun(
        RunContext context,
        AgentLoopState restoredChatState) {}
