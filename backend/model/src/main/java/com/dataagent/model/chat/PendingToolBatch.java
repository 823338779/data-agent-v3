package com.dataagent.model.chat;

import com.dataagent.model.tool.ToolBatchOrigin;
import java.util.List;
import java.util.Objects;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;

/**
 * 当前 Agent 运行时尚未执行完的工具批次断点。
 *
 * @param origin            发起本批工具调用的助手消息定位（所在 Run 及序号）
 * @param completedReceipts 挂起前已经执行并落库的回执前缀，恢复时不重跑
 * @param pendingQuestion   当前挂起调用直接向用户发起的问题（ask_user 或 startWorkFlow 启动确认）；已进入工作流等待结果时为 null
 */
public record PendingToolBatch(ToolBatchOrigin origin, List<ToolResultPart> completedReceipts,
        PendingQuestion pendingQuestion) {

    public PendingToolBatch {
        Objects.requireNonNull(origin, "工具批次来源不能为空");
        completedReceipts = List.copyOf(completedReceipts);
    }

    public static PendingToolBatch awaitingUserAnswer(PendingQuestion pendingQuestion,
            List<ToolResultPart> completedReceipts, ToolBatchOrigin origin) {
        Objects.requireNonNull(pendingQuestion, "待答问题不能为空");
        return new PendingToolBatch(origin, completedReceipts, pendingQuestion);
    }

    public static PendingToolBatch awaitingToolResult(List<ToolResultPart> completedReceipts,
            ToolBatchOrigin origin) {
        return new PendingToolBatch(origin, completedReceipts, null);
    }

    /** 校验已完成前缀并返回当前挂起的工具调用。 */
    public AssistantMessage.ToolCall pausedToolCall(AssistantMessage batch) {
        List<AssistantMessage.ToolCall> calls = batch.getToolCalls();
        if (completedReceipts.size() >= calls.size()) {
            throw new IllegalStateException("原批次没有剩余工具调用");
        }
        for (int index = 0; index < completedReceipts.size(); index++) {
            if (!completedReceipts.get(index).id().equals(calls.get(index).id())) {
                throw new IllegalStateException("已完成回执与原批次不匹配");
            }
        }
        AssistantMessage.ToolCall paused = calls.get(completedReceipts.size());
        if (pendingQuestion != null) {
            if (!pendingQuestion.toolCallId().equals(paused.id())) {
                throw new IllegalStateException("待答断点与原调用不匹配");
            }
        } else if ("ask_user".equals(paused.name())) {
            throw new IllegalStateException("ask_user 断点缺少待答问题");
        }
        return paused;
    }
}
