package com.metricplatform.runtimeimpl.agent;

/**
 * 流式文本和工具事件；text、tool、status 仅在对应事件中提供。
 */
public record AgentEvent(AgentEventTypeEnum type, String threadId, int iteration,
        String text, AgentToolCall tool, AgentStatusEnum status) {
}
