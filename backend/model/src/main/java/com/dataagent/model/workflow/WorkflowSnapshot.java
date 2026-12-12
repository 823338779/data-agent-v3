package com.dataagent.model.workflow;

import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.UserAnswer;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** 同一节点访问的业务数据、子执行和人机交互作为一个检查点提交。 */
public record WorkflowSnapshot(String workflowName, int definitionVersion, String nodeId, String nodeVisitId,
        Map<String, Object> businessData, WorkflowReactState activeReactState, PendingQuestion pendingQuestion, UserAnswer answer) {
    public WorkflowSnapshot {
        businessData = Collections.unmodifiableMap(new LinkedHashMap<>(businessData));
    }

    public static WorkflowSnapshot start(String workflowName, int definitionVersion, String firstNodeId, Map<String, Object> businessData) {
        // 节点名用于定位代码，visitId 用于区分同一节点的多次访问。
        return new WorkflowSnapshot(workflowName, definitionVersion, firstNodeId, UUID.randomUUID().toString(), businessData, null, null, null);
    }

    public WorkflowSnapshot withAnswer(UserAnswer claimed) {
        // 领取答复只补充当前快照的输入，不移动节点或重置帧。
        return new WorkflowSnapshot(workflowName, definitionVersion, nodeId, nodeVisitId, businessData, activeReactState, pendingQuestion, claimed);
    }
}
