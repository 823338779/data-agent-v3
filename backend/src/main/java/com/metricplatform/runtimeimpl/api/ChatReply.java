package com.metricplatform.runtimeimpl.api;

import com.metricplatform.runtimeimpl.agent.AgentStatusEnum;

/**
 * 同步对话结果；达到上限时 answer 为 null。
 */
public record ChatReply(String threadId, String answer, AgentStatusEnum status, int iterations) {
}
