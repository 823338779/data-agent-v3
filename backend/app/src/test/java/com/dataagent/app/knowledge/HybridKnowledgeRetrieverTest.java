package com.dataagent.app.knowledge;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import com.dataagent.model.knowledge.KnowledgeChunk;
import com.dataagent.model.knowledge.KnowledgeSearchHit;
import com.dataagent.model.knowledge.RankedKnowledgeHit;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HybridKnowledgeRetrieverTest {

    @Test
    void returnsEmptyWithoutCallingExternalServicesWhenUserHasNoKnowledgeBases() {
        UUID userId = UUID.randomUUID();
        StubKnowledgeBasePersistenceService kbService = new StubKnowledgeBasePersistenceService(List.of());
        StubKnowledgeDocumentPersistenceService docService = new StubKnowledgeDocumentPersistenceService(Set.of());
        StubKnowledgeIndexStore indexStore = new StubKnowledgeIndexStore();
        AtomicBoolean embedCalled = new AtomicBoolean(false);
        EmbeddingClient embeddingClient = inputs -> {
            embedCalled.set(true);
            return List.of();
        };

        HybridKnowledgeRetriever retriever = new HybridKnowledgeRetriever(
                kbService, docService, indexStore, embeddingClient, 20, 1.0, 20, 0.55f, 60);

        List<KnowledgeSearchHit> hits = retriever.search(userId, "GMV 口径", null, 5);

        assertTrue(hits.isEmpty());
        assertFalse(embedCalled.get());
        assertFalse(indexStore.bm25Called);
    }

    @Test
    void returnsEmptyWhenRequestedKnowledgeBaseIsNotOwnedByUser() {
        UUID userId = UUID.randomUUID();
        UUID ownedKb = UUID.randomUUID();
        UUID otherKb = UUID.randomUUID();
        StubKnowledgeBasePersistenceService kbService = new StubKnowledgeBasePersistenceService(List.of(ownedKb));
        StubKnowledgeDocumentPersistenceService docService = new StubKnowledgeDocumentPersistenceService(Set.of());
        StubKnowledgeIndexStore indexStore = new StubKnowledgeIndexStore();
        EmbeddingClient embeddingClient = inputs -> List.of(new float[]{0.1f, 0.2f});

        HybridKnowledgeRetriever retriever = new HybridKnowledgeRetriever(
                kbService, docService, indexStore, embeddingClient, 20, 1.0, 20, 0.55f, 60);

        List<KnowledgeSearchHit> hits = retriever.search(userId, "GMV", otherKb, 5);

        assertTrue(hits.isEmpty());
        assertFalse(indexStore.bm25Called);
    }

    @Test
    void filtersOutSoftDeletedDocumentsAfterRrfFusion() {
        UUID userId = UUID.randomUUID();
        UUID kbId = UUID.randomUUID();
        UUID activeDoc = UUID.randomUUID();
        UUID deletedDoc = UUID.randomUUID();
        StubKnowledgeBasePersistenceService kbService = new StubKnowledgeBasePersistenceService(List.of(kbId));
        StubKnowledgeDocumentPersistenceService docService = new StubKnowledgeDocumentPersistenceService(Set.of(activeDoc));
        StubKnowledgeIndexStore indexStore = new StubKnowledgeIndexStore();
        indexStore.bm25Result = List.of(
                new RankedKnowledgeHit(KnowledgeChunk.buildChunkId(deletedDoc, 0), kbId, "指标", deletedDoc, "旧文档", "", "旧内容", 15.0),
                new RankedKnowledgeHit(KnowledgeChunk.buildChunkId(activeDoc, 0), kbId, "指标", activeDoc, "新文档", "", "新内容", 10.0)
        );
        EmbeddingClient embeddingClient = inputs -> List.of(new float[]{0.1f, 0.2f});

        HybridKnowledgeRetriever retriever = new HybridKnowledgeRetriever(
                kbService, docService, indexStore, embeddingClient, 20, 1.0, 20, 0.55f, 60);

        List<KnowledgeSearchHit> hits = retriever.search(userId, "GMV", null, 5);

        assertEquals(1, hits.size());
        assertEquals(activeDoc, hits.get(0).documentId());
    }
}
