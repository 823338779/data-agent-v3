package com.metricplatform.runtimeimpl.persistence;

import java.util.List;
import java.util.Optional;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;

/** 按 sessionId 保存会话与执行进度。一个实例可由多个 Agent 并发复用。 */
public interface Saver {
    /** 原子登记本轮提问并返回此前的历史。会话已有活动运行时抛出 {@link ActiveConversationRunException}。 */
    RunStartContext begin(String sessionId, UserMessage question);

    /** 按运行内序号保存模型发出工具请求时的完整助手消息。 */
    void appendAssistant(String runId, int sequence, int modelIteration, AssistantMessage message);

    /** 独立提交单个工具回执，关联发起调用的助手消息，并记录耗时（毫秒）。 */
    void appendToolResult(String runId, int sequence, int modelIteration, int assistantSequence,
            ToolResultPart result, long durationMs);

    /** 原子提交终态和可选的最后一条助手消息。异常结束时的正文作为部分输出保存。 */
    void finish(String runId, ConversationRunStatus status, String note, int sequence, int modelIteration,
            AssistantMessage finalMessage);

    /** 按最近活动时间倒序返回至多 50 个会话，时间相同时按 sessionId 升序。 */
    List<ConversationSummary> recent();

    /** 返回指定会话的一致快照。 */
    Optional<ConversationSnapshot> snapshot(String sessionId);

    /** 删除会话。会话仍有活动运行时抛出 {@link ActiveConversationRunException}。 */
    void clear(String sessionId);

    /** 单实例服务冷启动时将遗留的活动 Run 标记为中断。 */
    void interruptActive();
}
