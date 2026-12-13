package com.dataagent.app.knowledge;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import com.dataagent.app.config.RagProperties;
import com.dataagent.model.knowledge.KnowledgeRetrievalCandidate;
import com.dataagent.model.knowledge.KnowledgeRetrievalReport;
import com.dataagent.model.knowledge.KnowledgeRetriever;
import com.dataagent.model.knowledge.KnowledgeSearchHit;
import com.dataagent.model.knowledge.RankedKnowledgeHit;
import com.dataagent.persistence.service.KnowledgeBasePersistenceService;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/** 在当前账号可用的知识库中执行 BM25 和 kNN 检索，按 RRF 融合排名返回分块。 */
@Service("knowledgeRetriever")
@ConditionalOnProperty(prefix = "app.rag", name = "enabled", havingValue = "true", matchIfMissing = true)
public class HybridKnowledgeRetriever implements KnowledgeRetriever {

    private final KnowledgeBasePersistenceService knowledgeBaseService;
    private final KnowledgeIndexStore indexStore;
    private final EmbeddingClient embeddingClient;
    private final int bm25TopK;
    private final double bm25MinScore;
    private final int vectorTopK;
    private final float vectorMinSimilarity;
    private final int rrfK;

    @Autowired
    public HybridKnowledgeRetriever(KnowledgeBasePersistenceService knowledgeBaseService,
            KnowledgeIndexStore indexStore,
            EmbeddingClient embeddingClient,
            RagProperties properties) {
        this(knowledgeBaseService, indexStore, embeddingClient,
                properties.getRetrieval().getBm25TopK(),
                properties.getRetrieval().getBm25MinScore(),
                properties.getRetrieval().getVectorTopK(),
                properties.getRetrieval().getVectorMinSimilarity(),
                properties.getRetrieval().getRrfK());
    }

    public HybridKnowledgeRetriever(KnowledgeBasePersistenceService knowledgeBaseService,
            KnowledgeIndexStore indexStore,
            EmbeddingClient embeddingClient,
            int bm25TopK,
            double bm25MinScore,
            int vectorTopK,
            float vectorMinSimilarity,
            int rrfK) {
        this.knowledgeBaseService = knowledgeBaseService;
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
        return search(userId, query, knowledgeBaseId, topK, null);
    }

    public KnowledgeRetrievalReport preview(UUID userId, String query, UUID knowledgeBaseId, int topK) {
        List<KnowledgeRetrievalCandidate> candidates = new ArrayList<>();
        List<KnowledgeSearchHit> hits = search(userId, query, knowledgeBaseId, topK, candidates);
        return new KnowledgeRetrievalReport(topK, bm25TopK, bm25MinScore, vectorTopK, vectorMinSimilarity,
                rrfK, hits.size(), candidates);
    }

    private List<KnowledgeSearchHit> search(UUID userId, String query, UUID knowledgeBaseId, int topK,
            @Nullable List<KnowledgeRetrievalCandidate> preview) {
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

        int fusionLimit = preview == null ? topK : bm25Hits.size() + vectorHits.size();
        List<KnowledgeSearchHit> fused = ReciprocalRankFusion.fuse(bm25Hits, vectorHits, rrfK, fusionLimit);
        if (preview == null) {
            return fused;
        } else {// 仅测试页补查未过阈值的分块，复用查询向量，补查结果不参与融合。
            KnowledgeRetrievalTrace trace = new KnowledgeRetrievalTrace(bm25Hits, vectorHits);
            if (bm25Hits.size() < bm25TopK) {
                indexStore.searchBm25(userId, allowedIds, trimmedQuery, bm25TopK, 0).stream()
                        .filter(hit -> hit.rawScore() < bm25MinScore)
                        .forEach(trace::recordBm25);
            }
            if (!vectors.isEmpty() && vectorHits.size() < vectorTopK) {
                // ES 的 cosine 检索返回 _score = (1 + 余弦相似度) / 2。
                indexStore.searchKnn(userId, allowedIds, vectors.get(0), vectorTopK, -1).stream()
                        .filter(hit -> hit.rawScore() < (1 + vectorMinSimilarity) / 2)
                        .forEach(trace::recordVector);
            }
            preview.addAll(trace.candidates(fused));
            return fused.subList(0, Math.min(topK, fused.size()));
        }
    }
}
