package com.dataagent.model.chat;

import com.dataagent.model.tool.ToolBatchOrigin;
import java.util.List;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;

/**
 * 工具暂停时的批次断点。
 *
 * @param pendingQuestion    本批次直接发起的 ask_user 问题，工作流问题由 WorkflowSnapshot 保存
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

    public boolean hasRemainingToolsAfterAnswer() {
        return !isWorkflowPause() && pendingQuestion == null;
    }

    /** 领取普通聊天回答时，只能为当前待答的 ask_user 写入回执。 */
    public AssistantMessage.ToolCall verifyForAnswerClaim(AssistantMessage batch) {
        if (isWorkflowPause() || pendingQuestion == null) {
            throw new IllegalStateException("当前批次没有待回答的 ask_user");
        }
        AssistantMessage.ToolCall askUser = nextCallAfterReceipts(batch);
        if (!"ask_user".equals(askUser.name()) || !pendingQuestion.toolCallId().equals(askUser.id())) {
            throw new IllegalStateException("待答断点与原调用不匹配");
        }
        return askUser;
    }

    /** 恢复时校验暂停点。若回答已写入回执，直接从下一项工具调用继续。 */
    public AssistantMessage.ToolCall verifyForResume(AssistantMessage batch) {
        if (!isWorkflowPause() && pendingQuestion != null) {
            return verifyForAnswerClaim(batch);
        }
        AssistantMessage.ToolCall next = nextCallAfterReceipts(batch);
        if (isWorkflowPause() && !"startWorkFlow".equals(next.name())) {
            throw new IllegalStateException("工作流断点与原调用不匹配");
        }
        return next;
    }

    private AssistantMessage.ToolCall nextCallAfterReceipts(AssistantMessage batch) {
        List<AssistantMessage.ToolCall> calls = batch.getToolCalls();
        if (completedReceipts.size() >= calls.size()) {
            throw new IllegalStateException("原批次没有剩余工具调用");
        }
        for (int index = 0; index < completedReceipts.size(); index++) {
            if (!completedReceipts.get(index).id().equals(calls.get(index).id())) {
                throw new IllegalStateException("已完成回执与原批次不匹配");
            }
        }
        return calls.get(completedReceipts.size());
    }

    public PendingToolBatch withOriginSequence(int assistantMessageSequence) {
        return new PendingToolBatch(pendingQuestion, completedReceipts, allowedToolNames,
                new ToolBatchOrigin(origin.runId(), assistantMessageSequence), fromWorkflowInstanceId);
    }
}
