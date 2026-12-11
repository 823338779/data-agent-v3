package com.dataagent.model.tool;

import java.util.List;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;

/** 遇到 startWorkFlow 工具，移交当前 Run 给指定工作流，保留此前已提交的回执。 */
public record WorkflowHandoffToolBatch(
        AssistantMessage.ToolCall call,
        String workflowName,
        String confirmedRequest,
        List<ToolResultPart> completedReceipts) implements ToolBatchOutcome {
    /** 冻结交接前已提交的前序回执列表。 */
    public WorkflowHandoffToolBatch {
        completedReceipts = List.copyOf(completedReceipts);
    }
}
