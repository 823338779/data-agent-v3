package com.dataagent.model.knowledge;

import java.util.UUID;

/** 单路检索（BM25 或向量）返回的已排序命中项。 */
public record RankedKnowledgeHit(
        String chunkId,
        UUID knowledgeBaseId,
        String knowledgeBaseName,
        UUID documentId,
        String documentTitle,
        String headingPath,
        String content,
        double rawScore,
        String contentHash) {

    public RankedKnowledgeHit(String chunkId, UUID knowledgeBaseId, String knowledgeBaseName, UUID documentId,
            String documentTitle, String headingPath, String content, double rawScore) {
        this(chunkId, knowledgeBaseId, knowledgeBaseName, documentId, documentTitle, headingPath, content, rawScore, null);
    }
}
