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
public record WorkflowSnapshot(String workflowName, int definitionVersion, String node, String visitId,
        Map<String, Object> data, ReactFrame activeReact, PendingQuestion pending, Answer answer) {
    public WorkflowSnapshot {
        data = Collections.unmodifiableMap(new LinkedHashMap<>(data));
    }

    public static WorkflowSnapshot start(String workflowName, int version, String firstNode, Map<String, Object> data) {
        // 节点名用于定位代码，visitId 用于区分同一节点的多次访问。
        return new WorkflowSnapshot(workflowName, version, firstNode, UUID.randomUUID().toString(), data, null, null, null);
    }

    public WorkflowSnapshot withAnswer(Answer claimed) {
        // 领取答复只补充当前快照的输入，不移动节点或重置帧。
        return new WorkflowSnapshot(workflowName, definitionVersion, node, visitId, data, activeReact, pending, claimed);
    }

    /** 节点内 ReAct 的工作消息；暂停时 pendingBatch 记录末尾工具批次的断点。 */
    public record ReactFrame(String visitId, String agentName, List<Message> messages, int iterations,
            PendingToolBatch pendingBatch) {
        public ReactFrame {
            messages = List.copyOf(messages);
        }
    }
    public record Answer(QuestionReply feedback, String text, String receivedAt) {}
}
