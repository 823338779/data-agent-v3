package com.dataagent.model.chat;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;
import org.springframework.ai.chat.messages.AssistantMessage;

/** 公开给聊天界面的待答问题。 */
public record PendingQuestion(String toolCallId, @JsonProperty("question") String questionText, @JsonProperty("options") List<String> answerOptions,
        @JsonProperty("kind") String questionKind, @JsonProperty("actions") List<String> allowedActions, boolean allowFreeText) {
    public PendingQuestion(String toolCallId, String questionText, List<String> answerOptions) {
        this(toolCallId, questionText, answerOptions, null, List.of(), true);
    }

    public PendingQuestion(String toolCallId, String questionText, List<String> answerOptions,
            String questionKind, List<String> allowedActions) {
        this(toolCallId, questionText, answerOptions, questionKind, allowedActions, true);
    }

    /** 仅允许用户在给定选项中选择，禁止自由输入其他回答。 */
    public static PendingQuestion strictOptions(String toolCallId, String questionText, List<String> answerOptions) {
        if (answerOptions.isEmpty()) {
            throw new IllegalArgumentException("严格选项问题至少提供一个选项");
        }
        return new PendingQuestion(toolCallId, questionText, answerOptions, null, List.of(), false);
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

    public boolean matches(QuestionReply reply) {
        return reply != null && toolCallId.equals(reply.toolCallId());
    }

    /** 业务动作必须来自本次展示的按钮；禁止自由输入时回答必须命中候选选项。 */
    public boolean accepts(QuestionReply reply, String answer) {
        if (!matches(reply) || answer == null || answer.isBlank()) return false;
        if (!allowedActions.isEmpty()) {
            return allowedActions.contains(reply.selectedAction() == null ? "" : reply.selectedAction());
        }
        if (reply.selectedAction() != null) return false;
        return allowFreeText || answerOptions.contains(answer);
    }
}
