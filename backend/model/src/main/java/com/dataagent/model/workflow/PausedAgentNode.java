package com.dataagent.model.workflow;

import com.dataagent.model.agent.AgentLoopState;

/** 工作流在 Agent 节点暂停等待用户回复时的现场：子 Agent 名称及其推理循环状态。 */
public record PausedAgentNode(String agentName, AgentLoopState agentState) {}
