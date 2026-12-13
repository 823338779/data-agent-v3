package com.dataagent.model.knowledge;

import com.dataagent.model.tool.ToolArgumentPatterns;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.ai.tool.annotation.ToolParam;

/** search_knowledge 工具入参。 */
public record SearchKnowledgeArguments(
        @ToolParam(description = "用于混合检索的非空问题或关键词，例如指标名、业务术语或规则描述。")
        @Schema(pattern = ToolArgumentPatterns.NON_BLANK)
        String query,
        @ToolParam(required = false, description = "要限定的知识库 UUID，从当前账号的知识库目录中选取。省略时检索账号下的全部知识库。")
        @Schema(format = "uuid")
        String knowledgeBaseId,
        @ToolParam(required = false, description = "按相关性返回的最大片段数，范围 1 到 10。省略时使用服务配置的默认值。")
        @Schema(minimum = "1", maximum = "10")
        Integer topK) {}
