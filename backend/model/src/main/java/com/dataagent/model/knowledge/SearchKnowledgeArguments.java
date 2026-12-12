package com.dataagent.model.knowledge;

import com.fasterxml.jackson.annotation.JsonPropertyDescription;

/** search_knowledge 工具入参。 */
public record SearchKnowledgeArguments(
        @JsonPropertyDescription("要检索的问题或关键词，例如指标名称、业务术语、表名或规则描述。")
        String query,
        @JsonPropertyDescription("可选，限定只在指定知识库 ID 内检索；不填则检索当前账号下的全部知识库。")
        String knowledgeBaseId,
        @JsonPropertyDescription("可选，返回的最大片段数，默认 5，最大 10。")
        Integer topK) {
}
