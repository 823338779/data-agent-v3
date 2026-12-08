package com.dataagent.model.chat;

import jakarta.validation.constraints.NotBlank;

/** 将本次用户回复关联到展示中的问题和模型工具调用。 */
public record QuestionReply(@NotBlank String interruptionId, @NotBlank String toolCallId) {}
