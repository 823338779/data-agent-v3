package com.metricplatform.runtimeimpl.agent;

/**
 * 工具执行的可展示信息；开始事件的 result 和 durationMs 为 null。
 */
public record AgentToolCall(String id, String name, String arguments, String result,
        boolean error, Long durationMs) {
}
