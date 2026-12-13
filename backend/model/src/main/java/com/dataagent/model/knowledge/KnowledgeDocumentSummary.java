package com.dataagent.model.knowledge;

import java.time.Instant;
import java.util.UUID;

/** 知识库下的 Markdown 文档摘要及索引状态。 */
public record KnowledgeDocumentSummary(
        UUID id,
        UUID knowledgeBaseId,
        String title,
        KnowledgeIndexStatus indexStatus,
        int chunkCount,
        String indexError,
        Instant indexedAt,
        Instant updatedAt,
        KnowledgeDocumentSource source) {
}
