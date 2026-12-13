package com.dataagent.model.knowledge;

import jakarta.validation.constraints.NotBlank;

public record BindFeishuDocumentRequest(@NotBlank(message = "飞书文档链接不能为空") String url) {
}
