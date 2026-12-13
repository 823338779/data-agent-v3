package com.dataagent.app.knowledge;

import java.util.List;
import java.util.UUID;

import com.dataagent.model.knowledge.KnowledgeChunk;
import com.dataagent.model.knowledge.RankedKnowledgeHit;

/** 记录 ES 写入与删除调用次数的测试替身。 */
public final class RecordingIndexStore implements KnowledgeIndexStore {
    public int replacedCount;
    boolean failReplacement;
    List<KnowledgeChunk> lastChunks = List.of();
    String bm25Query;
    int deleteDocumentCount;
    int deleteKbCount;
    boolean throwOnDelete;

    @Override
    public void ensureIndexExists() {
    }

    @Override
    public void replaceDocumentChunks(UUID userId, UUID documentId, List<KnowledgeChunk> chunks, List<float[]> vectors) {
        replacedCount++;
        if (failReplacement) {
            throw new IllegalStateException("ES unavailable");
        }
        lastChunks = chunks;
    }

    @Override
    public void deleteByDocument(UUID userId, UUID documentId) {
        deleteDocumentCount++;
        if (throwOnDelete) {
            throw new IllegalStateException("ES unavailable");
        }
    }

    @Override
    public void deleteByKnowledgeBase(UUID userId, UUID knowledgeBaseId) {
        deleteKbCount++;
        if (throwOnDelete) {
            throw new IllegalStateException("ES unavailable");
        }
    }

    @Override
    public List<RankedKnowledgeHit> searchBm25(UUID userId, List<UUID> knowledgeBaseIds, String query,
            int topK, double minScore) {
        bm25Query = query;
        return List.of();
    }

    @Override
    public List<RankedKnowledgeHit> searchKnn(UUID userId, List<UUID> knowledgeBaseIds, float[] queryVector,
            int topK, float minSimilarity) {
        return List.of();
    }
}
