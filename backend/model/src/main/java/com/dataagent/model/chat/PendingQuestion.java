package com.dataagent.model.chat;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;
import org.springframework.ai.chat.messages.AssistantMessage;

/** 公开给聊天界面的待答问题。 */
public record PendingQuestion(String toolCallId, @JsonProperty("question") String questionText, @JsonProperty("options") List<String> answerOptions,
        @JsonProperty("kind") String questionKind, @JsonProperty("actions") List<String> allowedActions, boolean allowFreeText,
        @JsonInclude(JsonInclude.Include.NON_NULL) String confirmationId) {
    public PendingQuestion(String toolCallId, String questionText, List<String> answerOptions) {
        this(toolCallId, questionText, answerOptions, null, List.of(), true);
    }

    public PendingQuestion(String toolCallId, String questionText, List<String> answerOptions,
            String questionKind, List<String> allowedActions) {
        this(toolCallId, questionText, answerOptions, questionKind, allowedActions, true);
    }

    public PendingQuestion(String toolCallId, String questionText, List<String> answerOptions,
            String questionKind, List<String> allowedActions, boolean allowFreeText) {
        this(toolCallId, questionText, answerOptions, questionKind, allowedActions, allowFreeText, null);
    }

    public PendingQuestion {
        answerOptions = List.copyOf(answerOptions);
        allowedActions = allowedActions == null ? List.of() : List.copyOf(allowedActions);
    }

    public void verifyAgainst(AssistantMessage batch) {
        if (batch.getToolCalls().stream().noneMatch(call -> toolCallId.equals(call.id()) && "ask_user".equals(call.name()))) {
            throw new IllegalStateException("待答问题与原工具调用不匹配");
        }
    }

    /** 业务动作必须来自本次展示的按钮；禁止自由输入时回答必须命中候选选项。 */
    public boolean accepts(QuestionReply reply, String answer) {
        if (reply == null || !toolCallId.equals(reply.toolCallId()) || answer == null || answer.isBlank()) return false;
        if ("memory".equals(questionKind)) {
            return confirmationId != null && !confirmationId.isBlank() && confirmationId.equals(reply.confirmationId())
                    && reply.selectedAction() != null && allowedActions.contains(reply.selectedAction());
        }
        if (reply.confirmationId() != null) return false;
        if (!allowedActions.isEmpty()) {
            return allowedActions.contains(reply.selectedAction() == null ? "" : reply.selectedAction());
        }
        if (reply.selectedAction() != null) return false;
        return allowFreeText || answerOptions.contains(answer);
    }
}
