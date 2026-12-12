package com.dataagent.app.knowledge;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import com.dataagent.model.knowledge.KnowledgeRetriever;
import com.dataagent.model.knowledge.KnowledgeSearchHit;
import com.dataagent.model.knowledge.RankedKnowledgeHit;
import com.dataagent.persistence.service.KnowledgeBasePersistenceService;
import com.dataagent.persistence.service.KnowledgeDocumentPersistenceService;
import org.springframework.util.StringUtils;

/** 执行“权限域过滤 -> BM25 + kNN 双路召回 -> RRF 融合 -> PG 活跃文档校验”的混合检索器。 */
public class HybridKnowledgeRetriever implements KnowledgeRetriever {

    private final KnowledgeBasePersistenceService knowledgeBaseService;
    private final KnowledgeDocumentPersistenceService documentService;
    private final KnowledgeIndexStore indexStore;
    private final EmbeddingClient embeddingClient;
    private final int bm25TopK;
    private final double bm25MinScore;
    private final int vectorTopK;
    private final float vectorMinSimilarity;
    private final int rrfK;

    public HybridKnowledgeRetriever(KnowledgeBasePersistenceService knowledgeBaseService,
            KnowledgeDocumentPersistenceService documentService,
            KnowledgeIndexStore indexStore,
            EmbeddingClient embeddingClient,
            int bm25TopK,
            double bm25MinScore,
            int vectorTopK,
            float vectorMinSimilarity,
            int rrfK) {
        this.knowledgeBaseService = knowledgeBaseService;
        this.documentService = documentService;
        this.indexStore = indexStore;
        this.embeddingClient = embeddingClient;
        this.bm25TopK = bm25TopK;
        this.bm25MinScore = bm25MinScore;
        this.vectorTopK = vectorTopK;
        this.vectorMinSimilarity = vectorMinSimilarity;
        this.rrfK = rrfK;
    }

    @Override
    public List<KnowledgeSearchHit> search(UUID userId, String query, UUID knowledgeBaseId, int topK) {
        if (userId == null || !StringUtils.hasText(query) || topK <= 0) {
            return List.of();
        }
        List<UUID> ownedIds = knowledgeBaseService.listActiveIdsByUser(userId);
        if (ownedIds.isEmpty()) {
            return List.of();
        }
        List<UUID> allowedIds;
        if (knowledgeBaseId != null) {
            if (!ownedIds.contains(knowledgeBaseId)) {
                return List.of();
            }
            allowedIds = List.of(knowledgeBaseId);
        } else {
            allowedIds = ownedIds;
        }

        String trimmedQuery = query.trim();
        List<RankedKnowledgeHit> bm25Hits = indexStore.searchBm25(
                userId, allowedIds, trimmedQuery, bm25TopK, bm25MinScore);
        List<float[]> vectors = embeddingClient.embed(List.of(trimmedQuery));
        List<RankedKnowledgeHit> vectorHits = vectors.isEmpty() ? List.of()
                : indexStore.searchKnn(userId, allowedIds, vectors.get(0), vectorTopK, vectorMinSimilarity);

        int candidateLimit = Math.max(topK * 2, topK);
        List<KnowledgeSearchHit> fused = ReciprocalRankFusion.fuse(bm25Hits, vectorHits, rrfK, candidateLimit);
        if (fused.isEmpty()) {
            return List.of();
        }

        List<UUID> candidateDocIds = fused.stream().map(KnowledgeSearchHit::documentId).distinct().toList();
        Set<UUID> activeDocIds = documentService.findActiveDocumentIds(userId, candidateDocIds);
        return fused.stream()
                .filter(hit -> activeDocIds.contains(hit.documentId()))
                .limit(topK)
                .toList();
    }
}
