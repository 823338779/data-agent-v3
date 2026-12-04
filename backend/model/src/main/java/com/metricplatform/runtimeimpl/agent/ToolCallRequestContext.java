package com.metricplatform.runtimeimpl.agent;

import lombok.Data;
import org.springframework.ai.chat.messages.AssistantMessage;

/** 标识模型请求的单次工具调用，供前后回调关联同一条记录。 */
@Data
public final class ToolCallRequestContext {
    /** 用户会话 ID。 */
    private final String sessionId;
    /** 本次提问的运行 ID。 */
    private final String runId;
    /** 发起调用的模型轮次。 */
    private final int modelIteration;
    /** 发起这批调用的助手消息在运行内的序号。 */
    private final int assistantMessageSequence;
    /** 模型提供的调用 ID、工具名和原始参数。 */
    private final AssistantMessage.ToolCall toolCall;
}
