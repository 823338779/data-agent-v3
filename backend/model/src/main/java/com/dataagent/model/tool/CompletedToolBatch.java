package com.dataagent.model.tool;

import java.util.List;
import org.springframework.ai.chat.messages.part.ToolResultPart;

/** 批次内全部工具均已执行并提交回执。 */
public record CompletedToolBatch(List<ToolResultPart> completedReceipts) implements ToolBatchOutcome {
    /** 冻结已完成回执列表。 */
    public CompletedToolBatch {
        completedReceipts = List.copyOf(completedReceipts);
    }
}
