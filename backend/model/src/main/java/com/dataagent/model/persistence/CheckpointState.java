package com.dataagent.model.persistence;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.ai.chat.messages.Message;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.PendingToolBatch;

/** 可恢复的 Agent 状态。运行时从 executionState 恢复执行，不解释 businessData 的键。 */
public record CheckpointState(AgentExecutionState executionState, Map<String, Object> businessData) {
    public CheckpointState {
        businessData = Collections.unmodifiableMap(new LinkedHashMap<>(businessData));
    }

    public static CheckpointState empty() {
        return new CheckpointState(new AgentExecutionState(List.of(), null), Map.of());
    }

    /** 模型工作消息与待答断点；有断点时消息末尾就是原工具批次。 */
    public record AgentExecutionState(List<Message> messages, PendingToolBatch pendingToolBatch) {
        public AgentExecutionState {
            messages = List.copyOf(messages);
        }

        public PendingQuestion pendingQuestion() {
            return pendingToolBatch == null ? null : pendingToolBatch.pendingQuestion();
        }
    }
}
