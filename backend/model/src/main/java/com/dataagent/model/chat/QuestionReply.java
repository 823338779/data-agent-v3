package com.dataagent.model.chat;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import jakarta.validation.constraints.NotBlank;

/** 将本次用户回复通过工具调用标识关联到待答问题。 */
public record QuestionReply(@NotBlank String toolCallId, @JsonProperty("action") String selectedAction,
        @JsonInclude(JsonInclude.Include.NON_NULL) String confirmationId) {
    public QuestionReply(String toolCallId, String selectedAction) {
        this(toolCallId, selectedAction, null);
    }
}
