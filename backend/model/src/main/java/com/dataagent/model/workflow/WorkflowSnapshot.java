package com.dataagent.model.workflow;

import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.chat.QuestionReply;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.ai.chat.messages.Message;

/** 同一节点访问的业务数据、子执行和人机交互作为一个检查点提交。 */
public record WorkflowSnapshot(String workflowName, int definitionVersion, String nodeId, String nodeVisitId,
        Map<String, Object> businessData, WorkflowReactState activeReactState, PendingQuestion pendingQuestion, WorkflowUserAnswer answer) {
    public WorkflowSnapshot {
        businessData = Collections.unmodifiableMap(new LinkedHashMap<>(businessData));
    }

    public static WorkflowSnapshot start(String workflowName, int definitionVersion, String firstNodeId, Map<String, Object> businessData) {
        // 节点名用于定位代码，visitId 用于区分同一节点的多次访问。
        return new WorkflowSnapshot(workflowName, definitionVersion, firstNodeId, UUID.randomUUID().toString(), businessData, null, null, null);
    }

    public WorkflowSnapshot withAnswer(WorkflowUserAnswer claimed) {
        // 领取答复只补充当前快照的输入，不移动节点或重置帧。
        return new WorkflowSnapshot(workflowName, definitionVersion, nodeId, nodeVisitId, businessData, activeReactState, pendingQuestion, claimed);
    }

    /** 节点内 ReAct 的工作消息；暂停时 pendingToolBatch 记录末尾工具批次的断点。 */
    public record WorkflowReactState(String nodeVisitId, String agentName, List<Message> messages, int modelIterationCount,
            PendingToolBatch pendingToolBatch) {
        public WorkflowReactState {
            messages = List.copyOf(messages);
        }
    }
    public record WorkflowUserAnswer(QuestionReply questionReply, String answerText, String receivedAt) {}
}
