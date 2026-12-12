package com.dataagent.model.persistence;

import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.PendingToolBatch;
import java.util.List;
import org.springframework.ai.chat.messages.Message;

/** 模型工作消息与待答断点；有断点时最近一条助手消息就是原工具批次。 */
public record AgentExecutionState(List<Message> messages, PendingToolBatch pendingToolBatch) {
    public AgentExecutionState {
        messages = List.copyOf(messages);
    }

    public PendingQuestion pendingQuestion() {
        return pendingToolBatch == null ? null : pendingToolBatch.pendingQuestion();
    }
}
