package com.dataagent.model.chat;

import java.util.List;
import org.springframework.ai.chat.messages.AssistantMessage;

/** 公开给聊天界面的待答问题。 */
public record PendingQuestion(String interruptionId, String toolCallId, String question, List<String> options,
        String kind, List<String> actions) {
    public PendingQuestion(String interruptionId, String toolCallId, String question, List<String> options) {
        this(interruptionId, toolCallId, question, options, null, List.of());
    }

    public PendingQuestion {
        options = List.copyOf(options);
        actions = actions == null ? List.of() : List.copyOf(actions);
    }

    public void verifyAgainst(AssistantMessage batch) {
        List<AssistantMessage.ToolCall> asks = batch.getToolCalls().stream().filter(call -> "ask_user".equals(call.name())).toList();
        if (asks.size() != 1 || !toolCallId.equals(asks.get(0).id())) {
            throw new IllegalStateException("待答问题与原工具调用不匹配");
        }
    }

    public boolean matches(QuestionReply reply) {
        return reply != null && interruptionId.equals(reply.interruptionId()) && toolCallId.equals(reply.toolCallId());
    }

    /** 业务动作必须来自本次展示的按钮；普通自由文本问题沿用原协议。 */
    public boolean accepts(QuestionReply reply, String answer) {
        if (!matches(reply) || answer == null || answer.isBlank()) return false;
        return actions.isEmpty() ? reply.action() == null : actions.contains(reply.action() == null ? "" : reply.action());
    }
}
