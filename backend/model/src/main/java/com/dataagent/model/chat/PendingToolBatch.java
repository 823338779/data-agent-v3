package com.dataagent.model.chat;

import com.dataagent.model.tool.ToolBatchOrigin;
import java.util.List;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;

/**
 * 工具暂停时的批次断点。
 *
 * @param pendingQuestion    待答问题；为 null 时回答已在回执中，恢复时直接执行剩余调用
 * @param completedReceipts  暂停前已经执行并落库的回执，恢复时不重跑
 * @param allowedToolNames   暂停时模型实际可用的工具名；旧快照缺少该信息时为 null
 * @param origin             原批次助手消息的定位信息（所在 Run 及序号）
 * @param fromWorkflowInstanceId 暂停在工作流工具时关联的工作流实例 ID；普通 ask_user 暂停时为 null
 */
public record PendingToolBatch(PendingQuestion pendingQuestion, List<ToolResultPart> completedReceipts,
        List<String> allowedToolNames, ToolBatchOrigin origin, String fromWorkflowInstanceId) {

    public PendingToolBatch {
        completedReceipts = List.copyOf(completedReceipts);
        allowedToolNames = allowedToolNames == null ? null : List.copyOf(allowedToolNames);
    }

    public PendingToolBatch(PendingQuestion pendingQuestion, List<ToolResultPart> completedReceipts,
            List<String> allowedToolNames, ToolBatchOrigin origin) {
        this(pendingQuestion, completedReceipts, allowedToolNames, origin, null);
    }

    public boolean isWorkflowPause() {
        return fromWorkflowInstanceId != null;
    }

    /** 回执必须依次对应批次前缀。仍在等待回答时，下一次调用必须是提问或工作流暂停点。 */
    public void verifyAgainst(AssistantMessage batch) {
        List<AssistantMessage.ToolCall> calls = batch.getToolCalls();
        for (int index = 0; index < completedReceipts.size(); index++) {
            if (index >= calls.size() || !completedReceipts.get(index).id().equals(calls.get(index).id())) {
                throw new IllegalStateException("已完成回执与原批次不匹配");
            }
        }
        int pausedIndex = completedReceipts.size();
        if (pausedIndex >= calls.size()) {
            throw new IllegalStateException("待答断点与原调用不匹配");
        }
        if (pendingQuestion == null) {
            return;
        }
        AssistantMessage.ToolCall pausedCall = calls.get(pausedIndex);
        if (isWorkflowPause()) {
            if (!"startWorkFlow".equals(pausedCall.name())) {
                throw new IllegalStateException("工作流断点与原调用不匹配");
            }
        } else if (!pausedCall.id().equals(pendingQuestion.toolCallId()) || !"ask_user".equals(pausedCall.name())) {
            throw new IllegalStateException("待答断点与原调用不匹配");
        }
    }

    public PendingToolBatch withOriginSequence(int assistantMessageSequence) {
        return new PendingToolBatch(pendingQuestion, completedReceipts, allowedToolNames,
                new ToolBatchOrigin(origin.runId(), assistantMessageSequence), fromWorkflowInstanceId);
    }

    public PendingToolBatch withWorkflowQuestion(PendingQuestion updatedQuestion) {
        return new PendingToolBatch(updatedQuestion, completedReceipts, allowedToolNames,
                origin, fromWorkflowInstanceId);
    }
}
