package com.dataagent.model.tool;

import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.memory.MemoryChange;

/** 暂停当前批次并等待用户回答的控制结果。 */
public record AwaitUserInputResult(PendingQuestion pendingQuestion, MemoryChange memoryChange) implements ToolExecutionResult {
    public AwaitUserInputResult(PendingQuestion pendingQuestion) {
        this(pendingQuestion, null);
    }
}
