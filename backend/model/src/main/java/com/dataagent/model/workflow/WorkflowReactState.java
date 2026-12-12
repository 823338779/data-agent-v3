package com.dataagent.model.workflow;

import com.dataagent.model.chat.PendingToolBatch;
import java.util.List;
import org.springframework.ai.chat.messages.Message;

/** 节点内 ReAct 的工作消息；暂停时 pendingToolBatch 记录最近一批工具调用的断点。 */
public record WorkflowReactState(String nodeVisitId, String agentName, List<Message> messages, int modelIterationCount,
        PendingToolBatch pendingToolBatch) {
    public WorkflowReactState {
        messages = List.copyOf(messages);
    }
}
