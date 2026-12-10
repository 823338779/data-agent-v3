package com.dataagent.model.chat;

import jakarta.validation.constraints.NotBlank;

/** 将本次用户回复通过工具调用标识关联到待答问题。 */
public record QuestionReply(@NotBlank String toolCallId, String action) {
    public QuestionReply(String toolCallId) {
        this(toolCallId, null);
    }
}
