package com.dataagent.model.agent;

import com.dataagent.model.tool.WorkflowHandoffToolBatch;
import java.util.List;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;

public record ReactLoopOutcome(AssistantMessage assistantMessage, WorkflowHandoffToolBatch workflowHandoff,
        int assistantMessageSequence, List<ToolResultPart> uncommittedReceipts) {
    public ReactLoopOutcome(AssistantMessage reply) { this(reply, null, 0, List.of()); }
}
