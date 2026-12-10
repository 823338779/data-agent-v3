package com.dataagent.model.chat;

import java.util.List;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;

/**
 * ask_user 暂停时的工具批次断点：原批次消息之外恢复所需的全部信息。
 *
 * @param question                展示给用户的问题，对应批次中 completedPrefix.size() 位置的 ask_user 调用
 * @param completedPrefix         提问前已经执行并落库的回执，恢复时不重跑
 * @param allowedToolNames        暂停时模型实际可用的工具名；旧快照缺少该信息时为 null
 * @param originRunId             原批次助手消息所在的 Run；旧快照缺少该信息时为 null
 * @param originAssistantSequence 原批次助手消息在 originRunId 内的序号
 */
public record PendingToolBatch(PendingQuestion pendingQuestion, List<ToolResultPart> completedReceipts,
        List<String> allowedToolNames, String originRunId, int originAssistantMessageSequence) {

    public PendingToolBatch {
        completedReceipts = List.copyOf(completedReceipts);
        allowedToolNames = allowedToolNames == null ? null : List.copyOf(allowedToolNames);
    }

    /** 已完成回执必须依次对应批次前缀，紧随其后的调用就是本次提问。 */
    public void verifyAgainst(AssistantMessage batch) {
        List<AssistantMessage.ToolCall> calls = batch.getToolCalls();
        for (int index = 0; index < completedReceipts.size(); index++) {
            if (index >= calls.size() || !completedReceipts.get(index).id().equals(calls.get(index).id())) {
                throw new IllegalStateException("已完成回执与原批次不匹配");
            }
        }
        int questionIndex = completedReceipts.size();
        if (questionIndex >= calls.size() || !calls.get(questionIndex).id().equals(pendingQuestion.toolCallId())
                || !"ask_user".equals(calls.get(questionIndex).name())) {
            throw new IllegalStateException("待答断点与原调用不匹配");
        }
    }

    public PendingToolBatch withOriginSequence(int originAssistantMessageSequence) {
        return new PendingToolBatch(pendingQuestion, completedReceipts, allowedToolNames, originRunId, originAssistantMessageSequence);
    }
}
