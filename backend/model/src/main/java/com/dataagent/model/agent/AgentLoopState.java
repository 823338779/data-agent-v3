package com.dataagent.model.agent;

import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.workflow.WorkflowSnapshot;
import java.util.ArrayList;
import java.util.List;
import lombok.Getter;
import lombok.Setter;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.part.MessagePart;
import org.springframework.ai.chat.messages.part.ToolCallPart;

/** 单个 ReAct Agent（主聊天或工作流 Agent 节点）的消息上下文、待执行工具批次与下一跳活动工作流快照链表指针。 */
public final class AgentLoopState {
    private List<Message> messages;
    @Getter @Setter private PendingToolBatch pendingToolBatch;
    @Getter @Setter private WorkflowSnapshot activeWorkflow;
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

    public boolean inWorkflow() {
        return activeWorkflow != null;
    }

    public String activeWorkflowInstanceId() {
        return activeWorkflow == null ? null : activeWorkflow.instanceId();
    }

    public PendingQuestion pendingQuestion() {
        if (activeWorkflow != null) {
            return activeWorkflow.pendingQuestion();
        }
        return pendingToolBatch == null ? null : pendingToolBatch.pendingQuestion();
    }
}
