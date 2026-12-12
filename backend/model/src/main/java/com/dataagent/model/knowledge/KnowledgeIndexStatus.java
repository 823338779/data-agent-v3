package com.dataagent.model.knowledge;

/** 知识库文档在 Elasticsearch 中的索引状态。 */
public enum KnowledgeIndexStatus {
    PENDING,
    INDEXED,
    FAILED
}
