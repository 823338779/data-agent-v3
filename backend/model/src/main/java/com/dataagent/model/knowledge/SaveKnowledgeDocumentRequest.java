package com.dataagent.model.knowledge;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/** 新建或更新 Markdown 文档请求。 */
public record SaveKnowledgeDocumentRequest(
        @NotBlank(message = "文档标题不能为空")
        @Size(max = 200, message = "文档标题不能超过 200 个字符")
        String title,
        @NotNull(message = "文档内容不能为空")
        @Size(max = 200000, message = "文档内容不能超过 200000 个字符")
        String content) {
}
