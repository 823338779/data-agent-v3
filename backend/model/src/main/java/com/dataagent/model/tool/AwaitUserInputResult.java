package com.dataagent.model.tool;

import com.dataagent.model.chat.PendingQuestion;

/** 暂停当前批次并等待用户回答的控制结果。 */
public record AwaitUserInputResult(PendingQuestion pendingQuestion) implements ToolExecutionResult {

}
