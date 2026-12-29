package com.dataagent.model.persistence;

import com.dataagent.model.agent.ContextCompression;
import com.dataagent.model.workflow.WorkflowNodeProgress;
import org.springframework.ai.chat.messages.Message;

/** 按会话写入顺序排列的消息和执行进度。进度事件不进入模型上下文。 */
public record ConversationHistoryEvent(Message message, WorkflowNodeProgress node, int iteration, ContextCompression compression) {
    public ConversationHistoryEvent(Message message, WorkflowNodeProgress node) {
        this(message, node, 0, null);
    }
}
