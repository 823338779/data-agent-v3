package com.dataagent.model.workflow;

import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.UserAnswer;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import lombok.With;

/** 工作流实例的当前节点快照。工作流共享变量在顶层保存，人工提问与子 Agent 暂停现场互斥。 */
public record WorkflowSnapshot(String instanceId, long instanceVersion,
        String workflowName, int definitionVersion, String nodeId, String nodeVisitId,
        Map<String, Object> variables, PausedAgentNode pausedAgent,
        PendingQuestion humanQuestion, @With UserAnswer pendingAnswer) {

    public static WorkflowSnapshot start(String workflowName, int definitionVersion, String firstNodeId, Map<String, Object> variables) {
        return new WorkflowSnapshot(UUID.randomUUID().toString(), 0, workflowName, definitionVersion,
                firstNodeId, UUID.randomUUID().toString(), new LinkedHashMap<>(variables), null, null, null);
    }

    public WorkflowNodeProgress progress(WorkflowNodeStatus status, String output) {
        return new WorkflowNodeProgress(instanceId, workflowName, nodeId, nodeVisitId, status, output);
    }

    public WorkflowSnapshot nextNode(String nextId, Map<String, Object> updatedVariables) {
        return new WorkflowSnapshot(instanceId, instanceVersion, workflowName, definitionVersion,
                nextId, UUID.randomUUID().toString(), new LinkedHashMap<>(updatedVariables), null, null, null);
    }

    public WorkflowSnapshot withVersion(long version) {
        return new WorkflowSnapshot(instanceId, version, workflowName, definitionVersion, nodeId, nodeVisitId,
                variables, pausedAgent, humanQuestion, pendingAnswer);
    }

    public PendingQuestion pendingQuestion() {
        return pausedAgent != null ? pausedAgent.agentState().pendingQuestion() : humanQuestion;
    }

    public WorkflowSnapshot withPausedAgent(String agentName, AgentLoopState agentState, Map<String, Object> updatedVariables) {
        return new WorkflowSnapshot(instanceId, instanceVersion, workflowName, definitionVersion, nodeId, nodeVisitId,
                new LinkedHashMap<>(updatedVariables), new PausedAgentNode(agentName, agentState), null, null);
    }

    public WorkflowSnapshot withHumanQuestion(PendingQuestion question, Map<String, Object> updatedVariables) {
        return new WorkflowSnapshot(instanceId, instanceVersion, workflowName, definitionVersion, nodeId, nodeVisitId,
                new LinkedHashMap<>(updatedVariables), null, question, null);
    }
}
