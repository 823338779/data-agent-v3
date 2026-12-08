package com.dataagent.model.workflow;

import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.QuestionReply;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.ai.chat.messages.Message;

/** 同一节点访问的业务数据、子执行和人机交互作为一个检查点提交。 */
public record WorkflowSnapshot(String definition, int definitionVersion, String node, String visitId,
        Map<String, Object> data, ReactFrame activeReact, Pending pending, Answer answer) {
    public WorkflowSnapshot {
        data = Collections.unmodifiableMap(new LinkedHashMap<>(data));
    }

    public static WorkflowSnapshot start(String definition, int version, String firstNode, Map<String, Object> data) {
        return new WorkflowSnapshot(definition, version, firstNode, UUID.randomUUID().toString(), data, null, null, null);
    }

    public WorkflowSnapshot withAnswer(Answer claimed) {
        return new WorkflowSnapshot(definition, definitionVersion, node, visitId, data, activeReact, pending, claimed);
    }

    public record ReactFrame(String visitId, String agentName, List<Message> messages, int iterations) {
        public ReactFrame {
            messages = List.copyOf(messages);
        }
    }
    public enum WaitKind { REACT_TOOL, NODE_INPUT, COMMIT_LOOKUP }
    public record Pending(WaitKind kind, String key, PendingQuestion question) {}
    public record Answer(QuestionReply feedback, String text, String receivedAt) {}
}
