package com.dataagent.model.chat;

import java.util.List;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;

/**
 * 工具暂停时的批次断点。
 *
 * @param pendingQuestion                展示给用户的问题
 * @param completedReceipts              暂停前已经执行并落库的回执，恢复时不重跑
 * @param allowedToolNames               暂停时模型实际可用的工具名；旧快照缺少该信息时为 null
 * @param originRunId                    原批次助手消息所在的 Run
 * @param originAssistantMessageSequence 原批次助手消息在 originRunId 内的序号
 * @param workflowInstanceId             暂停在工作流或委派工具时关联的工作流实例 ID；普通 ask_user 暂停时为 null
 */
public record PendingToolBatch(PendingQuestion pendingQuestion, List<ToolResultPart> completedReceipts,
        List<String> allowedToolNames, String originRunId, int originAssistantMessageSequence,
        String workflowInstanceId) {

    public PendingToolBatch {
        completedReceipts = List.copyOf(completedReceipts);
        allowedToolNames = allowedToolNames == null ? null : List.copyOf(allowedToolNames);
    }

    public PendingToolBatch(PendingQuestion pendingQuestion, List<ToolResultPart> completedReceipts,
            List<String> allowedToolNames, String originRunId, int originAssistantMessageSequence) {
        this(pendingQuestion, completedReceipts, allowedToolNames, originRunId, originAssistantMessageSequence, null);
    }

    public boolean isWorkflowPause() {
        return workflowInstanceId != null;
    }

    /** 已完成回执必须依次对应批次前缀，紧随其后的调用就是本次暂停点（ask_user、delegate_agent 或 startWorkFlow）。 */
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
        AssistantMessage.ToolCall pausedCall = calls.get(pausedIndex);
        if (isWorkflowPause()) {
            if (!"startWorkFlow".equals(pausedCall.name()) && !"delegate_agent".equals(pausedCall.name())) {
                throw new IllegalStateException("工作流断点与原调用不匹配");
            }
        } else if (!pausedCall.id().equals(pendingQuestion.toolCallId()) || !"ask_user".equals(pausedCall.name())) {
            throw new IllegalStateException("待答断点与原调用不匹配");
        }
    }

    public PendingToolBatch withOriginSequence(int originAssistantMessageSequence) {
        return new PendingToolBatch(pendingQuestion, completedReceipts, allowedToolNames, originRunId,
                originAssistantMessageSequence, workflowInstanceId);
    }

    public PendingToolBatch withWorkflowQuestion(PendingQuestion updatedQuestion) {
        return new PendingToolBatch(updatedQuestion, completedReceipts, allowedToolNames, originRunId,
                originAssistantMessageSequence, workflowInstanceId);
    }
}
