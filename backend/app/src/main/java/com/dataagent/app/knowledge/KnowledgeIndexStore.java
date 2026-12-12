package com.dataagent.app.knowledge;

import java.util.List;
import java.util.UUID;

import com.dataagent.model.knowledge.KnowledgeChunk;
import com.dataagent.model.knowledge.RankedKnowledgeHit;

/** Elasticsearch 知识分块索引与检索存储接口。 */
public interface KnowledgeIndexStore {

    void ensureIndexExists();

    void replaceDocumentChunks(UUID userId, UUID documentId, List<KnowledgeChunk> chunks, List<float[]> vectors);

    void deleteByDocument(UUID userId, UUID documentId);

    void deleteByKnowledgeBase(UUID userId, UUID knowledgeBaseId);

    List<RankedKnowledgeHit> searchBm25(UUID userId, List<UUID> knowledgeBaseIds, String query, int topK, double minScore);

    List<RankedKnowledgeHit> searchKnn(UUID userId, List<UUID> knowledgeBaseIds, float[] queryVector, int topK, float minSimilarity);
}
