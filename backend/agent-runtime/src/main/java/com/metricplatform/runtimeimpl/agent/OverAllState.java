package com.metricplatform.runtimeimpl.agent;

import java.util.HashMap;
import java.util.LinkedHashMap;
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
        values.remove(AgentHook.MESSAGES);
        var restoredMessages = (List<?>) state.getOrDefault(AgentHook.MESSAGES, List.of());
        messages = List.copyOf(ConversationTranscript.copyMessages(
                restoredMessages.stream().map(Message.class::cast).toList()));
    }

    /** 导出消息与业务状态的独立副本，后续运行修改不会改变本次快照。 */
    public Map<String, Object> data() {
        var snapshot = ConversationTranscript.copyValues(values);
        snapshot.put(AgentHook.MESSAGES, ConversationTranscript.copyMessages(messages));
        return snapshot;
    }

    public List<Message> messages() {
        return messages;
    }

    public <T> Optional<T> value(String key, Class<T> type) {
        Object value = AgentHook.MESSAGES.equals(key) ? messages : values.get(key);
        return Optional.ofNullable(value).map(type::cast);
    }

    /** 普通键覆盖旧值，消息默认追加。整批替换由 Hook 显式指定。 */
    void updateState(Map<String, Object> updates) {
        updates.forEach((key, value) -> {
            if (AgentHook.MESSAGES.equals(key)) {
                messages = mergeMessages(value);
            } else {
                values.put(key, value);
            }
        });
    }

    private List<Message> mergeMessages(Object update) {
        var ordered = new LinkedHashMap<Object, Message>();
        if (update instanceof ReplaceAllWith replacement) {
            replacement.messages().forEach(message -> putMessage(ordered, message));
        } else {
            messages.forEach(message -> putMessage(ordered, message));
            if (update instanceof Message message) {
                putMessage(ordered, message);
            } else {
                for (Object item : (List<?>) update) putMessage(ordered, Message.class.cast(item));
            }
        }
        return List.copyOf(ordered.values());
    }

    private void putMessage(Map<Object, Message> ordered, Message message) {
        // 有 messageId 的消息原位更新；匿名消息以插入位置为键，每条都保留。
        Object id = message.getMetadata().get("messageId");
        ordered.put(id instanceof String key && !key.isBlank() ? key : ordered.size(), message);
    }

    /** 用给定的完整列表替换工作消息，例如压缩后的摘要与最近对话。 */
    public record ReplaceAllWith(List<Message> messages) {
        public ReplaceAllWith {
            messages = List.copyOf(messages);
        }
    }
}
