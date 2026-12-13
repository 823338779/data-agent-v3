package com.dataagent.app.knowledge;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import com.dataagent.app.config.RagProperties;
import com.dataagent.model.knowledge.KnowledgeRetrievalCandidate;
import com.dataagent.model.knowledge.KnowledgeRetrievalReport;
import com.dataagent.model.knowledge.KnowledgeSearchHit;
import com.dataagent.model.knowledge.RankedKnowledgeHit;
import com.dataagent.persistence.entity.KnowledgeDocumentSourceEntity;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class KnowledgeRetrievalPreviewTest {
    private final UUID userId = UUID.randomUUID();
    private final UUID kbId = UUID.randomUUID();
    private final UUID docId = UUID.randomUUID();
    private final UUID otherDoc = UUID.randomUUID();
    private final InMemoryKnowledgeDocumentService docs =
            InMemoryKnowledgeDocumentService.indexed(userId, kbId, docId, otherDoc);
    private final StubKnowledgeIndexStore index = new StubKnowledgeIndexStore();
    private final AtomicInteger embeddings = new AtomicInteger();
    private final HybridKnowledgeRetriever retriever = new HybridKnowledgeRetriever(
            new StubKnowledgeBasePersistenceService(List.of(kbId)), docs, index, inputs -> {
                embeddings.incrementAndGet();
                return List.of(new float[]{1, 0});
            }, 3, 1.0, 3, 0.55f);

    @Test
    void defaultFusionFavorsVectorAtEqualRanksAndKeepsBm25FirstOnTies() {
        index.bm25Result = List.of(hit(docId, 0, 10), hit(docId, 1, 8));
        index.knnResult = List.of(hit(docId, 2, 0.9), hit(docId, 3, 0.8), hit(docId, 1, 0.7));
        HybridKnowledgeRetriever business = new HybridKnowledgeRetriever(
                new StubKnowledgeBasePersistenceService(List.of(kbId)), docs, index,
                inputs -> List.of(new float[]{1, 0}), new RagProperties());

        List<KnowledgeSearchHit> hits = business.search(userId, "退款", kbId, 4);
        KnowledgeRetrievalReport report = business.preview(userId, "退款", kbId, 4);

        assertEquals(3, report.bm25RrfK());
        assertEquals(2, report.vectorRrfK());
        assertEquals(List.of(docId + "#1", docId + "#2", docId + "#0", docId + "#3"),
                hits.stream().map(KnowledgeSearchHit::chunkId).toList());
        assertEquals(1.0 / (3 + 2) + 1.0 / (2 + 3), hits.get(0).score(), 1e-9);
        assertEquals(1.0 / 3, hits.get(1).score(), 1e-9);
        assertEquals(1.0 / 4, hits.get(2).score(), 1e-9);
        assertEquals(1.0 / 4, hits.get(3).score(), 1e-9);
        assertEquals(hits.stream().map(KnowledgeSearchHit::score).toList(),
                report.candidates().stream().map(KnowledgeRetrievalCandidate::rrfScore).toList());
    }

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
        assertEquals(1.0 / 4, second.rrfScore(), 1e-9);
        assertEquals(0.7, second.vectorScore());
        assertNull(second.vectorRank());
        KnowledgeRetrievalCandidate rejected = report.candidates().get(2);
        assertEquals(0.118, rejected.bm25Score());
        assertEquals(0.2, rejected.cosineSimilarity(), 1e-6);
        assertNull(rejected.rrfScore());
    }

    @Test
    void showsAllBelowThresholdChunksFromElasticsearchWhenNoHitsQualify() {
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
        index.bm25Result = List.of(hit(otherDoc, 0, 5), hit(otherDoc, 1, 4), hit(docId, 2, 3));
        index.knnResult = List.of(hit(otherDoc, 0, 0.95), hit(otherDoc, 1, 0.9), hit(docId, 2, 0.85));

        KnowledgeRetrievalReport report = retriever.preview(userId, "退款", null, 1);

        assertEquals(1, report.returnedCount());
        assertEquals(List.of(otherDoc + "#0", otherDoc + "#1", docId + "#2"),
                report.candidates().stream().map(KnowledgeRetrievalCandidate::chunkId).toList());
        assertEquals(1.0 / 6 + 1.0 / 5, report.candidates().get(2).rrfScore(), 1e-9);
        assertEquals(1, index.bm25Calls);
        assertEquals(1, index.knnCalls);
    }

    @Test
    void excludesResidualChunksFromSearchAndDiagnosticCandidates() {
        UUID deletedDoc = UUID.randomUUID();
        index.bm25Result = List.of(hit(deletedDoc, 0, 10), hit(docId, 0, 1.2));
        index.knnResult = List.of(hit(deletedDoc, 1, 0.99));
        index.unfilteredKnn = List.of(hit(deletedDoc, 2, 0.4));
        KnowledgeRetrievalReport report = retriever.preview(userId, "退款", null, 3);
        assertEquals(1, report.returnedCount());
        assertEquals(1, docs.lookupCount);
        assertEquals(1, report.candidates().size());
        assertEquals(docId + "#0", report.candidates().get(0).chunkId());
        assertEquals(1, report.candidates().get(0).bm25Rank());
    }

    @Test
    void excludesStaleAndUnversionedManualChunksFromSearchAndPreview() {
        index.bm25Result = List.of(new RankedKnowledgeHit(docId + "#0", kbId, "知识库", docId,
                "标题", "", "旧正文", 2.5, "old"));
        index.knnResult = List.of(new RankedKnowledgeHit(docId + "#1", kbId, "知识库", docId,
                "标题", "", "当前正文", 0.95, "current"));
        index.unfilteredBm25 = List.of(new RankedKnowledgeHit(docId + "#2", kbId, "知识库", docId,
                "标题", "", "无哈希正文", 0.2, null));
        List<KnowledgeSearchHit> hits = retriever.search(userId, "退款", kbId, 2);
        assertEquals(List.of(docId + "#1"), hits.stream().map(KnowledgeSearchHit::chunkId).toList());
        KnowledgeRetrievalReport report = retriever.preview(userId, "退款", kbId, 2);
        assertEquals(List.of(docId + "#1"), report.candidates().stream().map(KnowledgeRetrievalCandidate::chunkId).toList());
    }

    @Test
    void dropsTheOldVersionWhenSyncCompletesBetweenSearches() {
        docs.insertSource(new KnowledgeDocumentSourceEntity(
                docId, kbId, "FEISHU", "docA", "https://test.feishu.cn/docx/docA", null));
        docs.findByIdAndUser(docId, kbId, userId).orElseThrow().setContentHash("old");
        RankedKnowledgeHit old = new RankedKnowledgeHit(docId + "#0", kbId, "知识库", docId,
                "标题", "", "过期正文", 2.5, "old");
        index.bm25Result = List.of(old);
        index.unfilteredBm25 = List.of(new RankedKnowledgeHit(docId + "#1", kbId, "知识库", docId,
                "标题", "", "过期补查", 0.1, "old"));
        HybridKnowledgeRetriever concurrent = new HybridKnowledgeRetriever(
                new StubKnowledgeBasePersistenceService(List.of(kbId)), docs, index, inputs -> {
                    docs.findByIdAndUser(docId, kbId, userId).orElseThrow().setContentHash("new");
                    return List.of(new float[]{1, 0});
                }, 3, 1, 3, 0.55f);
        assertTrue(concurrent.search(userId, "退款", kbId, 1).isEmpty());
        index.knnResult = List.of(new RankedKnowledgeHit(docId + "#0", kbId, "知识库", docId,
                "标题", "", "新正文", 0.9, "new"));
        KnowledgeRetrievalReport result = concurrent.preview(userId, "退款", kbId, 2);
        assertEquals(1, result.candidates().size());
        assertEquals("新正文", result.candidates().get(0).content());
        assertNull(result.candidates().get(0).bm25Rank());
    }

    @Test
    void emptyResultsSkipDocumentLookup() {
        assertTrue(retriever.preview(userId, "退款", kbId, 5).candidates().isEmpty());
        assertEquals(0, docs.lookupCount);
    }

    @Test
    void foreignKnowledgeBaseNeverRunsDiagnosticSearches() {
        assertTrue(retriever.preview(userId, "退款", UUID.randomUUID(), 5).candidates().isEmpty());
        assertEquals(0, embeddings.get());
        assertEquals(0, index.bm25Calls + index.knnCalls);
    }

    private RankedKnowledgeHit hit(UUID document, int index, double score) {
        return new RankedKnowledgeHit(document + "#" + index, kbId, "知识库", document,
                "测试文档", "章节", "内容", score, "current");
    }
}
