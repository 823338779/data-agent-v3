package com.dataagent.model.persistence;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.ai.chat.messages.Message;
import com.dataagent.model.chat.PendingQuestion;

/** 可恢复的 Agent 状态。运行时从 system 恢复执行，不解释 businessData 的键。 */
public record CheckpointState(SystemState system, Map<String, Object> businessData) {
    public CheckpointState {
        businessData = Collections.unmodifiableMap(new LinkedHashMap<>(businessData));
    }

    public static CheckpointState empty() {
        return new CheckpointState(new SystemState(List.of(), null), Map.of());
    }

    public record SystemState(List<Message> messages, PendingQuestion pendingQuestion) {
        public SystemState {
            messages = List.copyOf(messages);
        }
    }
}
