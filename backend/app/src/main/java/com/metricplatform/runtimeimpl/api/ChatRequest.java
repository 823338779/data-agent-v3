package com.metricplatform.runtimeimpl.api;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * 基础文本对话请求，会话标识由客户端生成。
 */
public record ChatRequest(
        @NotBlank @Pattern(regexp = "[a-zA-Z0-9_-]{1,100}") String threadId,
        @NotBlank @Size(max = 16000) String message) {
}
