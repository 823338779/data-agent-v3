package com.dataagent.model.api;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/** 用户为已有会话设置的单行标题。 */
public record ConversationTitleRequest(
        @NotBlank @Size(max = 100) @Pattern(regexp = "[^\\p{Cc}\\p{Zl}\\p{Zp}]+") String title) {
    public ConversationTitleRequest {
        if (title != null) title = title.strip();
    }
}
