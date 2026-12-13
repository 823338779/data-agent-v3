package com.dataagent.model.knowledge;

import java.time.Instant;
import java.util.UUID;

/** 包含完整 Markdown 正文的文档详情。 */
public record KnowledgeDocumentDetail(
        UUID id,
        UUID knowledgeBaseId,
        String title,
        String content,
        KnowledgeIndexStatus indexStatus,
        int chunkCount,
        String indexError,
        Instant indexedAt,
        Instant updatedAt,
        KnowledgeDocumentSource source) {
}
