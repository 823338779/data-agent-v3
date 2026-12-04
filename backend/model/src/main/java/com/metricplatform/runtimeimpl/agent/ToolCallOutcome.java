package com.metricplatform.runtimeimpl.agent;

import lombok.Data;
import org.springframework.ai.chat.messages.part.ToolResultPart;

/** 单次工具请求的最终处理结果，供结束回调记录。 */
@Data
public final class ToolCallOutcome {
    /** 与开始回调共享的请求上下文。 */
    private final ToolCallRequestContext request;
    /** 表示回执的提交结果，或该请求已被跳过。 */
    private final Status status;
    /** 工具的成功或错误回执，跳过执行时为空。 */
    private final ToolResultPart receipt;
    /** 从开始处理请求到取得回执的毫秒数，跳过执行时为空。 */
    private final Long durationMs;
    /** 产生错误回执、写入失败或跳过调用的原因。 */
    private final Throwable failure;

    /** 区分回执已提交、写入失败和工具尚未执行三种终态。 */
    public enum Status {
        /** 成功或错误回执均已提交，可从会话历史读取。 */
        RECEIPT_COMMITTED,
        /** 已取得回执，但写入失败。 */
        RECEIPT_WRITE_FAILED,
        /** 请求因取消或前一回执写入失败而跳过。 */
        SKIPPED_BEFORE_EXECUTION
    }
}
