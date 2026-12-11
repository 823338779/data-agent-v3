package com.dataagent.model.tool;

import java.util.List;
import com.dataagent.model.chat.PendingQuestion;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;

/** 遇到 ask_user 工具，暂停批次等待用户输入，保留此前已提交的回执。 */
public record AwaitingUserInputToolBatch(
        AssistantMessage.ToolCall call,
        PendingQuestion pendingQuestion,
        List<ToolResultPart> completedReceipts) implements ToolBatchOutcome {
    /** 冻结暂停前已提交的前序回执列表。 */
    public AwaitingUserInputToolBatch {
        completedReceipts = List.copyOf(completedReceipts);
    }
}
