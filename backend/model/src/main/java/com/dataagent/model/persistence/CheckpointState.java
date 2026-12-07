package com.dataagent.model.persistence;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.ai.chat.messages.Message;

/** 可恢复的 Agent 状态。运行时从 system 恢复执行，不解释 businessData 的键。 */
public record CheckpointState(SystemState system, Map<String, Object> businessData) {
    public CheckpointState {
        businessData = Collections.unmodifiableMap(new LinkedHashMap<>(businessData));
    }

    public static CheckpointState empty() {
        return new CheckpointState(new SystemState(List.of(), Map.of()), Map.of());
    }

    /** workflow 由工作流引擎编码和解释，包含待回复问题及子 Agent 恢复点。 */
    public record SystemState(List<Message> messages, Map<String, Object> workflow) {
        public SystemState {
            messages = List.copyOf(messages);
            workflow = Collections.unmodifiableMap(new LinkedHashMap<>(workflow));
        }
    }

    /** 只用于迁移已解码的旧版平面快照。旧轮次编号不会恢复到新 Run。 */
    @SuppressWarnings("unchecked")
    public static CheckpointState fromLegacy(Map<String, Object> decoded) {
        Map<String, Object> business = new LinkedHashMap<>(decoded);
        Object messages = business.remove("messages");
        Object workflow = business.remove("workflow");
        business.remove("modelIteration");
        List<Message> transcript = messages == null ? List.of()
                : ((List<?>) messages).stream().map(Message.class::cast).toList();
        Map<String, Object> graph = workflow == null ? Map.of() : (Map<String, Object>) workflow;
        return new CheckpointState(new SystemState(transcript, graph), business);
    }
}
