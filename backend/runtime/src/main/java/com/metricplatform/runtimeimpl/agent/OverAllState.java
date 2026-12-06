package com.metricplatform.runtimeimpl.agent;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.ai.chat.messages.Message;

import com.metricplatform.runtimeimpl.helper.ConversationTranscript;

/** 一次 Agent 运行的工作消息和 Hook 状态，在模型和工具轮次间共享。 */
public final class OverAllState {
    private final Map<String, Object> values;
    private List<Message> messages;

    public OverAllState(List<Message> messages) {
        values = new HashMap<>();
        this.messages = List.copyOf(messages);
    }

    public OverAllState(Map<String, Object> state) {
        values = ConversationTranscript.copyValues(state);
        values.remove(Hook.MESSAGES);
        List<?> restoredMessages = (List<?>) state.getOrDefault(Hook.MESSAGES, List.of());
        messages = List.copyOf(ConversationTranscript.copyMessages(
                restoredMessages.stream().map(Message.class::cast).toList()));
    }

    /** 导出消息与业务状态的独立副本，后续运行修改不会改变本次快照。 */
    public Map<String, Object> data() {
        Map<String, Object> snapshot = ConversationTranscript.copyValues(values);
        snapshot.put(Hook.MESSAGES, ConversationTranscript.copyMessages(messages));
        return snapshot;
    }

    public List<Message> messages() {
        return messages;
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> workflow() {
        return (Map<String, Object>) values.getOrDefault("workflow", Map.of());
    }

    void saveWorkflow(Map<String, Object> checkpoint) {
        if (checkpoint.isEmpty()) values.remove("workflow");
        else values.put("workflow", checkpoint);
    }

    public <T> Optional<T> value(String key, Class<T> type) {
        Object value = Hook.MESSAGES.equals(key) ? messages : values.get(key);
        return Optional.ofNullable(value).map(type::cast);
    }

    /** 普通键覆盖旧值，消息默认追加。整批替换由 Hook 显式指定。 */
    void updateState(Map<String, Object> updates) {
        updates.forEach((key, value) -> {
            if (Hook.MESSAGES.equals(key)) {
                messages = mergeMessages(value);
            } else {
                values.put(key, value);
            }
        });
    }

    private List<Message> mergeMessages(Object update) {
        if (update instanceof ReplaceAllWith replacement) {
            return replacement.messages();
        }
        ArrayList<Message> updated = new ArrayList<>(messages);
        if (update instanceof Message message) {
            updated.add(message);
        } else {
            for (Object item : (List<?>) update) updated.add(Message.class.cast(item));
        }
        return List.copyOf(updated);
    }

    /** 用给定的完整列表替换工作消息，例如压缩后的摘要与最近对话。 */
    public record ReplaceAllWith(List<Message> messages) {
        public ReplaceAllWith {
            messages = List.copyOf(messages);
        }
    }
}
