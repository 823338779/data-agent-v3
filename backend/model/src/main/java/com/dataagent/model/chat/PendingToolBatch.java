package com.dataagent.model.chat;

import com.dataagent.model.memory.MemoryChange;
import java.util.List;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;

/**
 * 工具暂停时的批次断点。记忆变更仅保存在服务端，回复不能改写。
 *
 * @param pendingQuestion         展示给用户的问题
 * @param completedReceipts      提问前已经执行并落库的回执，恢复时不重跑
 * @param allowedToolNames        暂停时模型实际可用的工具名；旧快照缺少该信息时为 null
 * @param originRunId             原批次助手消息所在的 Run；旧快照缺少该信息时为 null
 * @param originAssistantMessageSequence 原批次助手消息在 originRunId 内的序号
 */
public record PendingToolBatch(PendingQuestion pendingQuestion, List<ToolResultPart> completedReceipts,
        List<String> allowedToolNames, String originRunId, int originAssistantMessageSequence, MemoryChange memoryChange) {

    public PendingToolBatch(PendingQuestion pendingQuestion, List<ToolResultPart> completedReceipts,
            List<String> allowedToolNames, String originRunId, int originAssistantMessageSequence) {
        this(pendingQuestion, completedReceipts, allowedToolNames, originRunId, originAssistantMessageSequence, null);
    }

    public PendingToolBatch {
        completedReceipts = List.copyOf(completedReceipts);
        allowedToolNames = allowedToolNames == null ? null : List.copyOf(allowedToolNames);
    }

    public String questionToolName() {
        if (memoryChange == null) return "ask_user";
        return switch (memoryChange.operation()) {
            case "create", "update" -> "memory_upsert";
            case "delete" -> "memory_delete";
            default -> throw new IllegalStateException("不支持的记忆变更");
        };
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
        boolean memory = "memory".equals(pendingQuestion.questionKind());
        if (questionIndex >= calls.size() || !calls.get(questionIndex).id().equals(pendingQuestion.toolCallId())
                || memory != (memoryChange != null) || !questionToolName().equals(calls.get(questionIndex).name())) {
            throw new IllegalStateException("待答断点与原调用不匹配");
        }
    }

    public PendingToolBatch withOriginSequence(int originAssistantMessageSequence) {
        return new PendingToolBatch(pendingQuestion, completedReceipts, allowedToolNames, originRunId, originAssistantMessageSequence, memoryChange);
    }
}
