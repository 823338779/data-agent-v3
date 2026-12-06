package com.metricplatform.runtimeimpl.workflow;

import jakarta.validation.constraints.NotBlank;

/** 标识用户实际看到的那次提问。 */
public record WorkflowFeedback(@NotBlank String interruptionId, @NotBlank String toolCallId) {}
