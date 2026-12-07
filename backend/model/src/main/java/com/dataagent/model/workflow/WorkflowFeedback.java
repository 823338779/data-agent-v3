package com.dataagent.model.workflow;

import jakarta.validation.constraints.NotBlank;

/** 将本次用户回复关联到展示中的问题和模型工具调用。 */
public record WorkflowFeedback(@NotBlank String interruptionId, @NotBlank String toolCallId, String selectedOption) {
    public WorkflowFeedback(String interruptionId, String toolCallId) {
        this(interruptionId, toolCallId, null);
    }
}
