package com.dataagent.app.knowledge;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import com.dataagent.model.knowledge.KnowledgeChunk;
import com.dataagent.model.knowledge.KnowledgeSearchHit;
import com.dataagent.model.knowledge.RankedKnowledgeHit;
import com.dataagent.persistence.service.KnowledgeBasePersistenceService;
import com.dataagent.persistence.service.KnowledgeDocumentPersistenceService;

/** 测试用混合检索替身，避免引入 Mockito 或嵌套类。 */
final class StubKnowledgeIndexStore implements KnowledgeIndexStore {
    boolean bm25Called;
    boolean knnCalled;
    List<RankedKnowledgeHit> bm25Result = List.of();
    List<RankedKnowledgeHit> knnResult = List.of();
    List<RankedKnowledgeHit> unfilteredBm25;
    List<RankedKnowledgeHit> unfilteredKnn;
    int bm25Calls;
    int knnCalls;

    @Override
    public void ensureIndexExists() {
    }

    @Override
    public void replaceDocumentChunks(UUID userId, UUID documentId, List<KnowledgeChunk> chunks, List<float[]> vectors) {
    }

    @Override
    public void deleteByDocument(UUID userId, UUID documentId) {
    }

    @Override
    public void deleteByKnowledgeBase(UUID userId, UUID knowledgeBaseId) {
    }

    @Override
    public List<RankedKnowledgeHit> searchBm25(UUID userId, List<UUID> knowledgeBaseIds, String query,
            int topK, double minScore) {
        bm25Called = true;
        bm25Calls++;
        if (minScore == 0 && unfilteredBm25 != null) return unfilteredBm25;
        return bm25Result;
    }

    @Override
    public List<RankedKnowledgeHit> searchKnn(UUID userId, List<UUID> knowledgeBaseIds, float[] queryVector,
            int topK, float minSimilarity) {
        knnCalled = true;
        knnCalls++;
        if (minSimilarity == -1 && unfilteredKnn != null) return unfilteredKnn;
        return knnResult;
    }
}
