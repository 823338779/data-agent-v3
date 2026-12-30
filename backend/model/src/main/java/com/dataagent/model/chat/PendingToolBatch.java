package com.dataagent.model.chat;

import com.dataagent.model.tool.ToolBatchOrigin;
import java.util.List;
import java.util.Objects;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;

/**
 * 工具暂停时的批次断点。
 *
 * @param mode                   显式挂起模式（等待用户回答或等待工作流结束）
 * @param pendingQuestion        本批次直接发起的 ask_user 问题，工作流问题由 WorkflowSnapshot 保存
 * @param completedReceipts      暂停前已经执行并落库的回执，恢复时不重跑
 * @param origin                 原批次助手消息的定位信息（所在 Run 及序号）
 * @param fromWorkflowInstanceId 暂停在工作流时关联的工作流实例 ID；普通 ask_user 暂停时为 null
 */
public record PendingToolBatch(PendingBatchMode mode, PendingQuestion pendingQuestion,
        List<ToolResultPart> completedReceipts, ToolBatchOrigin origin, String fromWorkflowInstanceId) {

    public PendingToolBatch {
        Objects.requireNonNull(mode, "待答批次模式不能为空");
        completedReceipts = List.copyOf(completedReceipts);
    }

    public static PendingToolBatch awaitingUserAnswer(PendingQuestion pendingQuestion,
            List<ToolResultPart> completedReceipts, ToolBatchOrigin origin) {
        Objects.requireNonNull(pendingQuestion, "ask_user 待答问题不能为空");
        return new PendingToolBatch(PendingBatchMode.AWAITING_USER_ANSWER, pendingQuestion,
                completedReceipts, origin, null);
    }

    public static PendingToolBatch awaitingWorkflow(List<ToolResultPart> completedReceipts,
            ToolBatchOrigin origin, String workflowInstanceId) {
        return new PendingToolBatch(PendingBatchMode.AWAITING_WORKFLOW, null,
                completedReceipts, origin, workflowInstanceId);
    }

    public boolean isWorkflowPause() {
        return mode == PendingBatchMode.AWAITING_WORKFLOW;
    }

    public PendingToolBatch withWorkflowInstanceId(String workflowInstanceId) {
        return new PendingToolBatch(PendingBatchMode.AWAITING_WORKFLOW, null,
                completedReceipts, origin, workflowInstanceId);
    }

    public PendingToolBatch withOriginSequence(int assistantMessageSequence) {
        return new PendingToolBatch(mode, pendingQuestion, completedReceipts,
                new ToolBatchOrigin(origin.runId(), assistantMessageSequence), fromWorkflowInstanceId);
    }

    /** 校验已完成前缀并返回当前挂起的工具调用（ask_user 或 startWorkFlow）。 */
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
        if (mode == PendingBatchMode.AWAITING_USER_ANSWER) {
            if (pendingQuestion == null || !"ask_user".equals(paused.name())
                    || !pendingQuestion.toolCallId().equals(paused.id())) {
                throw new IllegalStateException("待答断点与原调用不匹配");
            }
        } else if (!"startWorkFlow".equals(paused.name())) {
            throw new IllegalStateException("工作流断点与原调用不匹配");
        }
        return paused;
    }
}
