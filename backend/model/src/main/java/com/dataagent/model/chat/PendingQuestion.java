package com.dataagent.model.chat;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;
import org.springframework.ai.chat.messages.AssistantMessage;

/** 公开给聊天界面的待答问题。 */
public record PendingQuestion(String toolCallId, @JsonProperty("question") String questionText, @JsonProperty("options") List<String> answerOptions,
        @JsonProperty("kind") String questionKind, @JsonProperty("actions") List<String> allowedActions) {
    public PendingQuestion(String toolCallId, String questionText, List<String> answerOptions) {
        this(toolCallId, questionText, answerOptions, null, List.of());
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

    /** 业务动作必须来自本次展示的按钮；普通自由文本问题沿用原协议。 */
    public boolean accepts(QuestionReply reply, String answer) {
        if (!matches(reply) || answer == null || answer.isBlank()) return false;
        return allowedActions.isEmpty() ? reply.selectedAction() == null : allowedActions.contains(reply.selectedAction() == null ? "" : reply.selectedAction());
    }
}
