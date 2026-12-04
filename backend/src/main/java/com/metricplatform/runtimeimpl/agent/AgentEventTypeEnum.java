package com.metricplatform.runtimeimpl.agent;

/**
 * Agent 对外发布的流式执行事件。
 */
public enum AgentEventTypeEnum {
    STARTED,
    MODEL_STARTED,
    TEXT_DELTA,
    MODEL_COMPLETED,
    TOOL_STARTED,
    TOOL_COMPLETED,
    COMPLETED,
    ERROR
}
