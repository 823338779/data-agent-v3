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
import org.springframework.ai.chat.messages.part.MessagePart;
import org.springframework.ai.chat.messages.part.ToolCallPart;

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

    public void removeToolCallsAfter(String toolCallId) {
        int index = lastAssistantIndex();
        AssistantMessage batch = (AssistantMessage) messages.get(index);
        List<MessagePart> retained = new ArrayList<>();
        boolean afterQuestion = false;
        for (MessagePart part : batch.getParts()) {
            if (part instanceof ToolCallPart call) {
                if (afterQuestion) continue;
                afterQuestion = call.toolCall().id().equals(toolCallId);
            }
            retained.add(part);
        }
        messages.set(index, AssistantMessage.builder().parts(retained).properties(batch.getMetadata()).build());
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

    public boolean inWorkflow() {
        return pendingToolBatch != null && pendingToolBatch.isWorkflowPause();
    }

    public String activeWorkflowInstanceId() {
        return inWorkflow() ? pendingToolBatch.fromWorkflowInstanceId() : null;
    }

    public void bindWorkflowInstanceId(String workflowInstanceId) {
        if (!inWorkflow()) {
            throw new IllegalStateException("当前状态未进入工作流");
        }
        if (workflowInstanceId == null || workflowInstanceId.isBlank()) {
            throw new IllegalArgumentException("工作流实例 ID 不能为空");
        }
        pendingToolBatch = pendingToolBatch.withWorkflowInstanceId(workflowInstanceId);
    }
}
