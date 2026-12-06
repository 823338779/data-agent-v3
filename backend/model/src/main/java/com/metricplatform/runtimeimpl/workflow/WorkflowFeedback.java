package com.metricplatform.runtimeimpl.workflow;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.util.List;

/** 标识展示中的中断。单次 ask_user 可直接使用聊天消息作为回答。 */
public record WorkflowFeedback(@NotBlank String interruptionId, @NotBlank String toolCallId, List<@NotNull @Valid Decision> decisions) {
    public enum Result { APPROVED, EDITED, REJECTED, RESPONDED }

    public record Decision(@NotBlank String toolCallId, @NotBlank String toolName, @NotNull Result result, String arguments, String response) {}

    public WorkflowFeedback(String interruptionId, String toolCallId) {
        this(interruptionId, toolCallId, null);
    }
}
