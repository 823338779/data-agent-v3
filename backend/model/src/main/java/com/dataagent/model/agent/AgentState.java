package com.dataagent.model.agent;

import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.workflow.WorkflowHandoff;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.Getter;
import lombok.Setter;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;

/** 一次聊天或节点访问的工作状态。节点轮次跨待答恢复，整个 Run 的轮次独立计数。 */
public final class AgentState {
    private List<Message> messages;
    @Getter @Setter private PendingToolBatch pendingToolBatch;
    @Getter @Setter private int modelIteration;
    @Getter @Setter private WorkflowHandoff workflowHandoff;
    @Getter private final Map<String, Object> businessData;

    public AgentState(List<Message> messages) {
        this(messages, new LinkedHashMap<>());
    }

    /** 聊天使用独立的业务数据，工作流节点和扩展共享本次访问的业务数据。 */
    public AgentState(List<Message> messages, Map<String, Object> businessData) {
        this.messages = new ArrayList<>(messages);
        this.businessData = businessData;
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
