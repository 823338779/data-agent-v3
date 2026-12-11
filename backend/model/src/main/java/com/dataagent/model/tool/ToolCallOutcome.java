package com.dataagent.model.tool;

import org.springframework.ai.chat.messages.part.ToolResultPart;

/** 单次工具请求的最终处理结果，供结束回调记录。 */
public record ToolCallOutcome(
        ToolInvocation invocation,
        CompletionStatus completionStatus,
        ToolResultPart receipt,
        Long durationMs,
        Throwable failure) {

}
