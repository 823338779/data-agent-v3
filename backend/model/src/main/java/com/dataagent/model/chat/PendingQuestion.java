package com.dataagent.model.chat;

import java.util.List;
import org.springframework.ai.chat.messages.AssistantMessage;

/** 公开给聊天界面的待答问题。 */
public record PendingQuestion(String interruptionId, String toolCallId, String question, List<String> options) {
    public PendingQuestion {
        options = List.copyOf(options);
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
}
