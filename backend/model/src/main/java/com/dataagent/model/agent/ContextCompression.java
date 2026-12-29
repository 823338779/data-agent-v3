package com.dataagent.model.agent;

import lombok.With;

/** 上下文压缩的公开统计。token 数按同一套消息与工具定义估算，不含摘要正文。 */
public record ContextCompression(@With ContextCompressionStatus status, String visitId, int messageCount,
        int tokensBefore, Integer tokensAfter, Long durationMs) {
}
