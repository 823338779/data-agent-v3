package com.dataagent.app.conversation;

import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.runtime.helper.ConversationTranscript;
import java.util.ArrayList;
import java.util.List;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;

/** 维护主对话断点外键关联的工作流暂停匹配校验与失效暂停闭合逻辑。 */
final class WorkflowPauseSupport {

    private WorkflowPauseSupport() {
    }

    static boolean matchesWaitingWorkflow(String workflowInstanceId, WorkflowSnapshot waiting) {
        return waiting != null
                && workflowInstanceId != null
                && workflowInstanceId.equals(waiting.instanceId())
                && waiting.pendingQuestion() != null;
    }

    static AgentLoopState closeExpiredWorkflowPause(AgentLoopState state) {
        AgentLoopState closed = ConversationTranscript.copyState(state);
        AssistantMessage batch = closed.lastAssistant();
        PendingToolBatch pending = closed.getPendingToolBatch();
        AssistantMessage.ToolCall workflowCall = pending.pausedToolCall(batch);
        List<ToolResultPart> receipts = new ArrayList<>(pending.completedReceipts());
        closed.removeToolCallsAfter(workflowCall.id());
        receipts.add(ConversationTranscript.toolResult(workflowCall, "工作流暂停点已失效，无法恢复"));
        closed.insertToolResponse(ToolResponseMessage.builder().results(receipts).build());
        closed.setPendingToolBatch(null);
        closed.setActiveWorkflow(null);
        return closed;
    }
}
