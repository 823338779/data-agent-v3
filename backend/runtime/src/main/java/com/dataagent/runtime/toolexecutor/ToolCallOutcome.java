package com.dataagent.runtime.toolexecutor;

import org.springframework.ai.chat.messages.part.ToolResultPart;

/** 单次工具请求的最终处理结果，供结束回调记录。 */
public record ToolCallOutcome(
        ToolInvocation invocation,
        CompletionStatus completionStatus,
        ToolResultPart receipt,
        Long durationMs,
        Throwable failure) {

    /** 区分回执已提交、写入失败和工具尚未执行三种终态。 */
    public enum CompletionStatus {
        /** 成功或错误回执均已提交，可从会话历史读取。 */
        RECEIPT_COMMITTED,
        /** 已取得回执，但写入失败。 */
        RECEIPT_WRITE_FAILED,
        /** 请求因取消或前一回执写入失败而跳过。 */
        SKIPPED_BEFORE_EXECUTION
    }
}
