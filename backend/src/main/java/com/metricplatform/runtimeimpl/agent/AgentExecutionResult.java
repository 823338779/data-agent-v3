package com.metricplatform.runtimeimpl.agent;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;

/**
 * 一次执行的消息快照；包含历史消息、每轮工具请求和工具结果。
 *
 * @param agentName Agent 名称
 * @param threadId 会话标识，无状态调用时为 null
 * @param messages 完整消息轨迹，列表不可修改
 * @param iterations 本次执行的模型调用次数，包括失败的调用
 * @param status 执行停止状态
 */
public record AgentExecutionResult(String agentName, String threadId, List<Message> messages,
        int iterations, AgentStatusEnum status) {

    public AgentExecutionResult {
        messages = List.copyOf(messages);
        Objects.requireNonNull(status, "执行状态不能为空");
    }

    /**
     * 仅在成功完成时返回最终回答，上限和失败状态不把中间输出当作答案。
     *
     * @return 最终回答，未完成时为空
     */
    public Optional<AssistantMessage> finalResponse() {
        if (this.status != AgentStatusEnum.COMPLETED) {
            return Optional.empty();
        }
        return Optional.of((AssistantMessage) this.messages.get(this.messages.size() - 1));
    }
}
