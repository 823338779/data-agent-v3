package com.dataagent.runtime.agent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.dataagent.runtime.hook.Hook;
import org.springframework.ai.chat.messages.Message;

import com.dataagent.model.agent.ToolCallRequestContext;
import com.dataagent.model.persistence.CheckpointState;
import com.dataagent.model.persistence.CheckpointState.ChatOrigin;
import com.dataagent.model.workflow.PendingQuestion;
import com.dataagent.model.persistence.CheckpointState.SystemState;
import com.dataagent.runtime.helper.ConversationTranscript;

/** 一次 Agent 运行的工作消息和 Hook 状态，在模型和工具轮次间共享。 */
public final class OverAllState {
    private final Map<String, Object> businessData;
    private List<Message> messages;
    private Map<String, Object> workflow;
    private PendingQuestion chatPending;
    private ChatOrigin chatOrigin;
    private Integer modelIteration;

    public OverAllState(List<Message> messages) {
        this.messages = List.copyOf(messages);
        workflow = Map.of();
        businessData = new LinkedHashMap<>();
    }

    public OverAllState(CheckpointState state) {
        messages = List.copyOf(ConversationTranscript.copyMessages(state.system().messages()));
        workflow = ConversationTranscript.copyValues(state.system().workflow());
        chatPending = state.system().chatPending();
        chatOrigin = state.system().chatOrigin();
        businessData = ConversationTranscript.copyValues(state.businessData());
    }

    /** 导出可持久化快照；Run 内轮次、模型选项和身份不随快照跨 Run。 */
    public CheckpointState checkpoint() {
        return new CheckpointState(new SystemState(ConversationTranscript.copyMessages(messages),
                ConversationTranscript.copyValues(workflow), chatPending, chatOrigin), ConversationTranscript.copyValues(businessData));
    }

    /** 模型拦截器的上下文视图；业务字段保留旧的读取方式，并可通过 businessData 读取同名字段。 */
    Map<String, Object> modelContext() {
        Map<String, Object> business = ConversationTranscript.copyValues(businessData);
        Map<String, Object> context = new LinkedHashMap<>(business);
        context.put(Hook.BUSINESS_DATA, business);
        context.put(Hook.MESSAGES, ConversationTranscript.copyMessages(messages));
        context.remove("workflow");
        if (!workflow.isEmpty()) context.put("workflow", ConversationTranscript.copyValues(workflow));
        context.remove(ToolCallRequestContext.MODEL_ITERATION);
        if (modelIteration != null) context.put(ToolCallRequestContext.MODEL_ITERATION, modelIteration);
        return context;
    }

    public List<Message> messages() {
        return messages;
    }

    Map<String, Object> workflow() {
        return workflow;
    }

    PendingQuestion chatPending() { return chatPending; }
    void setChatPending(PendingQuestion pending, ChatOrigin origin) {
        chatPending = pending;
        chatOrigin = origin;
    }

    void saveWorkflow(Map<String, Object> checkpoint) {
        workflow = ConversationTranscript.copyValues(checkpoint);
    }

    void setModelIteration(int modelIteration) {
        this.modelIteration = modelIteration;
    }

    public <T> Optional<T> businessValue(String key, Class<T> type) {
        return Optional.ofNullable(businessData.get(key)).map(type::cast);
    }

    /** 旧 Hook 通过 value 读取消息、模型轮次或普通业务键；同名业务键使用 businessValue。 */
    public <T> Optional<T> value(String key, Class<T> type) {
        Object value = switch (key) {
            case Hook.MESSAGES -> messages;
            case "workflow" -> workflow.isEmpty() ? null : ConversationTranscript.copyValues(workflow);
            case ToolCallRequestContext.MODEL_ITERATION -> modelIteration;
            default -> businessData.get(key);
        };
        return Optional.ofNullable(value).map(type::cast);
    }

    /** 兼容 Hook 的消息更新与普通业务键；只有内部方法可更新工作流和轮次。 */
    void updateState(Map<String, Object> updates) {
        updates.forEach((key, value) -> {
            switch (key) {
                case Hook.MESSAGES -> messages = mergeMessages(value);
                case Hook.BUSINESS_DATA -> updateBusinessData(value);
                case "workflow", ToolCallRequestContext.MODEL_ITERATION ->
                        throw new IllegalArgumentException("Hook 不可写入系统状态：" + key);
                default -> businessData.put(key, value);
            }
        });
    }

    private void updateBusinessData(Object value) {
        ((Map<?, ?>) value).forEach((key, item) -> businessData.put((String) key, item));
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
