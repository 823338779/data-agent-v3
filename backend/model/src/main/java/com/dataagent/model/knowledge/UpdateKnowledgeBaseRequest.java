package com.dataagent.model.knowledge;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** 更新知识库请求。 */
public record UpdateKnowledgeBaseRequest(
        @NotBlank(message = "知识库名称不能为空")
        @Size(max = 120, message = "知识库名称不能超过 120 个字符")
        String name,
        @Size(max = 1000, message = "知识库描述不能超过 1000 个字符")
        String description) {
}
