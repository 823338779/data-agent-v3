package com.dataagent.model.workflow;

import com.dataagent.model.agent.AgentState;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.UserAnswer;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.With;

/** 同一次节点访问共享一份工作状态。直接提问与 Agent 工具提问各有唯一来源。 */
public record WorkflowSnapshot(String workflowName, int definitionVersion, String nodeId, String nodeVisitId,
        @With AgentState nodeState, String activeAgentName, String activeVisitId,
        @With PendingQuestion directQuestion, @With UserAnswer answer) {

    public static WorkflowSnapshot start(String workflowName, int definitionVersion, String firstNodeId, Map<String, Object> businessData) {
        AgentState state = new AgentState(List.of(), new LinkedHashMap<>(businessData));
        return new WorkflowSnapshot(workflowName, definitionVersion, firstNodeId, UUID.randomUUID().toString(),
                state, null, null, null, null);
    }

    public Map<String, Object> businessData() {
        return nodeState.getBusinessData();
    }

    public PendingQuestion pendingQuestion() {
        return activeAgentName == null ? directQuestion : nodeState.pendingQuestion();
    }

    public WorkflowSnapshot withAgent(String agentName, AgentState state) {
        return new WorkflowSnapshot(workflowName, definitionVersion, nodeId, nodeVisitId,
                state, agentName, agentName == null ? null : nodeVisitId, null, null);
    }
}
