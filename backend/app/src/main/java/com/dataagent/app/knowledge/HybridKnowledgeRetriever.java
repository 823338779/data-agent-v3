package com.dataagent.app.knowledge;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import com.dataagent.app.config.RagProperties;
import com.dataagent.model.knowledge.KnowledgeDocumentVersion;
import com.dataagent.model.knowledge.KnowledgeRetrievalCandidate;
import com.dataagent.model.knowledge.KnowledgeRetrievalReport;
import com.dataagent.model.knowledge.KnowledgeRetriever;
import com.dataagent.model.knowledge.KnowledgeSearchHit;
import com.dataagent.model.knowledge.RankedKnowledgeHit;
import com.dataagent.persistence.service.KnowledgeBasePersistenceService;
import com.dataagent.persistence.service.KnowledgeDocumentPersistenceService;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/** 在当前账号可用的知识库中执行 BM25 和 kNN 检索，按 RRF 融合排名返回分块。 */
@Service("knowledgeRetriever")
@ConditionalOnProperty(prefix = "app.rag", name = "enabled", havingValue = "true", matchIfMissing = true)
public class HybridKnowledgeRetriever implements KnowledgeRetriever {

    // 同名次时向量贡献更高，向量第 2 名与 BM25 第 1 名同分。
    private static final int BM25_RRF_K = 3;
    private static final int VECTOR_RRF_K = 2;

    private final KnowledgeBasePersistenceService knowledgeBaseService;
    private final KnowledgeDocumentPersistenceService documents;
    private final KnowledgeIndexStore indexStore;
    private final EmbeddingClient embeddingClient;
    private final int bm25TopK;
    private final double bm25MinScore;
    private final int vectorTopK;
    private final float vectorMinSimilarity;

    @Autowired
    public HybridKnowledgeRetriever(KnowledgeBasePersistenceService knowledgeBaseService,
            KnowledgeDocumentPersistenceService documents,
            KnowledgeIndexStore indexStore,
            EmbeddingClient embeddingClient,
            RagProperties properties) {
        this(knowledgeBaseService, documents, indexStore, embeddingClient,
                properties.getRetrieval().getBm25TopK(),
                properties.getRetrieval().getBm25MinScore(),
                properties.getRetrieval().getVectorTopK(),
                properties.getRetrieval().getVectorMinSimilarity());
    }

    public HybridKnowledgeRetriever(KnowledgeBasePersistenceService knowledgeBaseService,
            KnowledgeDocumentPersistenceService documents,
            KnowledgeIndexStore indexStore,
            EmbeddingClient embeddingClient,
            int bm25TopK,
            double bm25MinScore,
            int vectorTopK,
            float vectorMinSimilarity) {
        this.knowledgeBaseService = knowledgeBaseService;
        this.documents = documents;
        this.indexStore = indexStore;
        this.embeddingClient = embeddingClient;
        this.bm25TopK = bm25TopK;
        this.bm25MinScore = bm25MinScore;
        this.vectorTopK = vectorTopK;
        this.vectorMinSimilarity = vectorMinSimilarity;
    }

    @Override
    public List<KnowledgeSearchHit> search(UUID userId, String query, UUID knowledgeBaseId, int topK) {
        return search(userId, query, knowledgeBaseId, topK, null);
    }

    public KnowledgeRetrievalReport preview(UUID userId, String query, UUID knowledgeBaseId, int topK) {
        List<KnowledgeRetrievalCandidate> candidates = new ArrayList<>();
        List<KnowledgeSearchHit> hits = search(userId, query, knowledgeBaseId, topK, candidates);
        return new KnowledgeRetrievalReport(topK, bm25TopK, bm25MinScore, vectorTopK, vectorMinSimilarity,
                BM25_RRF_K, VECTOR_RRF_K, hits.size(), candidates);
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
        List<float[]> vectors = embeddingClient.embedQueries(List.of(trimmedQuery));
        List<RankedKnowledgeHit> vectorHits = vectors.isEmpty() ? List.of()
                : indexStore.searchKnn(userId, allowedIds, vectors.get(0), vectorTopK, vectorMinSimilarity);

        // 预览的补查也参与文档有效性校验，但不参与融合。
        List<RankedKnowledgeHit> lowBm25 = preview != null && bm25Hits.size() < bm25TopK
                ? indexStore.searchBm25(userId, allowedIds, trimmedQuery, bm25TopK, 0).stream()
                        .filter(hit -> hit.rawScore() < bm25MinScore).toList() : List.of();
        // ES 的 cosine 检索返回 _score = (1 + 余弦相似度) / 2。
        List<RankedKnowledgeHit> lowVector = preview != null && !vectors.isEmpty() && vectorHits.size() < vectorTopK
                ? indexStore.searchKnn(userId, allowedIds, vectors.get(0), vectorTopK, -1).stream()
                        .filter(hit -> hit.rawScore() < (1 + vectorMinSimilarity) / 2).toList() : List.of();
        Set<UUID> ids = Stream.of(bm25Hits, vectorHits, lowBm25, lowVector)
                .flatMap(List::stream).map(RankedKnowledgeHit::documentId).collect(Collectors.toSet());
        if (ids.isEmpty()) {
            return List.of();
        }
        // 两路检索之间可能已同步完成。仅比较 ID 和索引状态会把旧分块当作新版本。
        Set<KnowledgeDocumentVersion> searchable = documents.findSearchableVersions(userId, ids);
        Predicate<RankedKnowledgeHit> eligible = hit -> allowedIds.contains(hit.knowledgeBaseId())
                && searchable.contains(new KnowledgeDocumentVersion(hit.documentId(), hit.knowledgeBaseId(), hit.contentHash()));
        bm25Hits = bm25Hits.stream().filter(eligible).toList();
        vectorHits = vectorHits.stream().filter(eligible).toList();

        int fusionLimit = preview == null ? topK : bm25Hits.size() + vectorHits.size();
        List<KnowledgeSearchHit> fused = ReciprocalRankFusion.fuse(
                bm25Hits, vectorHits, BM25_RRF_K, VECTOR_RRF_K, fusionLimit);
        if (preview == null) {
            return fused;
        }
        KnowledgeRetrievalTrace trace = new KnowledgeRetrievalTrace(bm25Hits, vectorHits);
        lowBm25.stream().filter(eligible).forEach(trace::recordBm25);
        lowVector.stream().filter(eligible).forEach(trace::recordVector);
        preview.addAll(trace.candidates(fused));
        return fused.subList(0, Math.min(topK, fused.size()));
    }
}
