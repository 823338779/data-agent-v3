package com.dataagent.app.knowledge;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import com.dataagent.model.knowledge.KnowledgeRetrievalCandidate;
import com.dataagent.model.knowledge.KnowledgeRetrievalReport;
import com.dataagent.model.knowledge.KnowledgeSearchHit;
import com.dataagent.model.knowledge.RankedKnowledgeHit;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class KnowledgeRetrievalPreviewTest {
    private final UUID userId = UUID.randomUUID();
    private final UUID kbId = UUID.randomUUID();
    private final UUID docId = UUID.randomUUID();
    private final StubKnowledgeIndexStore index = new StubKnowledgeIndexStore();
    private final AtomicInteger embeddings = new AtomicInteger();
    private final HybridKnowledgeRetriever retriever = new HybridKnowledgeRetriever(
            new StubKnowledgeBasePersistenceService(List.of(kbId)), index, inputs -> {
                embeddings.incrementAndGet();
                return List.of(new float[]{1, 0});
            }, 3, 1.0, 3, 0.55f, 60);

    @Test
    void preservesBusinessRankingAndShowsRejectedScoresWithoutGivingThemRrfCredit() {
        index.bm25Result = List.of(hit(docId, 0, 2.5), hit(docId, 1, 1.0));
        index.knnResult = List.of(hit(docId, 1, 0.9));
        index.unfilteredBm25 = List.of(hit(docId, 0, 2.5), hit(docId, 1, 1.0), hit(docId, 2, 0.118));
        index.unfilteredKnn = List.of(hit(docId, 1, 0.9), hit(docId, 0, 0.7), hit(docId, 2, 0.6));

        List<KnowledgeSearchHit> business = retriever.search(userId, "退款", kbId, 1);
        assertEquals(1, index.bm25Calls);
        assertEquals(1, index.knnCalls);
        KnowledgeRetrievalReport report = retriever.preview(userId, "退款", kbId, 1);
        assertEquals(2, embeddings.get());
        assertEquals(1, report.returnedCount());
        assertEquals(3, report.candidates().size());
        KnowledgeRetrievalCandidate first = report.candidates().get(0);
        assertEquals(business.get(0).chunkId(), first.chunkId());
        assertEquals(business.get(0).score(), first.rrfScore());
        assertEquals(2, first.bm25Rank());
        assertEquals(1, first.vectorRank());
        assertEquals(0.8, first.cosineSimilarity(), 1e-6);

        KnowledgeRetrievalCandidate second = report.candidates().get(1);
        assertEquals(1.0 / 61, second.rrfScore(), 1e-9);
        assertEquals(0.7, second.vectorScore());
        assertNull(second.vectorRank());
        KnowledgeRetrievalCandidate rejected = report.candidates().get(2);
        assertEquals(0.118, rejected.bm25Score());
        assertEquals(0.2, rejected.cosineSimilarity(), 1e-6);
        assertNull(rejected.rrfScore());
    }

    @Test
    void showsAllBelowThresholdChunksFromElasticsearchWhenNoHitsQualify() {
        UUID otherDoc = UUID.randomUUID();
        index.unfilteredBm25 = List.of(hit(otherDoc, 0, 0.4), hit(docId, 1, 0.1));
        index.unfilteredKnn = List.of(hit(otherDoc, 0, 0.6));
        KnowledgeRetrievalReport report = retriever.preview(userId, "退款", null, 5);
        assertEquals(0, report.returnedCount());
        assertEquals(2, report.candidates().size());
        assertEquals(otherDoc + "#0", report.candidates().get(0).chunkId());
        assertEquals(0.6, report.candidates().get(0).vectorScore());
        assertEquals(docId + "#1", report.candidates().get(1).chunkId());
        assertNull(report.candidates().get(1).vectorScore());
    }

    @Test
    void countsOnlyTopKAndShowsAllRankedChunksWithoutRepeatingFullSearches() {
        UUID otherDoc = UUID.randomUUID();
        index.bm25Result = List.of(hit(otherDoc, 0, 5), hit(otherDoc, 1, 4), hit(docId, 2, 3));
        index.knnResult = List.of(hit(otherDoc, 0, 0.95), hit(otherDoc, 1, 0.9), hit(docId, 2, 0.85));

        KnowledgeRetrievalReport report = retriever.preview(userId, "退款", null, 1);

        assertEquals(1, report.returnedCount());
        assertEquals(List.of(otherDoc + "#0", otherDoc + "#1", docId + "#2"),
                report.candidates().stream().map(KnowledgeRetrievalCandidate::chunkId).toList());
        assertEquals(2.0 / 63, report.candidates().get(2).rrfScore(), 1e-9);
        assertEquals(1, index.bm25Calls);
        assertEquals(1, index.knnCalls);
    }

    @Test
    void foreignKnowledgeBaseNeverRunsDiagnosticSearches() {
        assertTrue(retriever.preview(userId, "退款", UUID.randomUUID(), 5).candidates().isEmpty());
        assertEquals(0, embeddings.get());
        assertEquals(0, index.bm25Calls + index.knnCalls);
    }

    private RankedKnowledgeHit hit(UUID document, int index, double score) {
        return new RankedKnowledgeHit(document + "#" + index, kbId, "知识库", document,
                "测试文档", "章节", "内容", score);
    }
}
