package com.dataagent.model.agent;

import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.PendingToolBatch;
import java.util.ArrayList;
import java.util.List;
import lombok.Getter;
import lombok.Setter;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;

/** 单个 ReAct Agent（主聊天或工作流 Agent 节点）的推理循环与断点状态。节点轮次跨待答恢复，聊天新 Run 重置。 */
public final class AgentLoopState {
    private List<Message> messages;
    @Getter @Setter private PendingToolBatch pendingToolBatch;
    @Getter @Setter private int loopIteration;
    @Getter @Setter private String stopCode;

    public AgentLoopState(List<Message> messages) {
        this.messages = new ArrayList<>(messages);
    }

    public List<Message> messages() {
        return List.copyOf(messages);
    }

    public void appendMessage(Message message) {
        messages.add(message);
    }

    public void replaceMessages(List<Message> updated) {
        messages = new ArrayList<>(updated);
    }

    public AssistantMessage lastAssistant() {
        return (AssistantMessage) messages.get(lastAssistantIndex());
    }

    /** Hook 可能在模型回复之后追加消息，工具回执仍须紧跟原请求。 */
    public void insertToolResponse(ToolResponseMessage response) {
        messages.add(lastAssistantIndex() + 1, response);
    }

    private int lastAssistantIndex() {
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i) instanceof AssistantMessage) return i;
        }
        throw new IllegalStateException("当前状态缺少助手消息");
    }

    public PendingQuestion pendingQuestion() {
        return pendingToolBatch == null ? null : pendingToolBatch.pendingQuestion();
    }
}
