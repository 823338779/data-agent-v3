package com.dataagent.app.knowledge;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import com.dataagent.model.knowledge.CreateKnowledgeBaseRequest;
import com.dataagent.model.knowledge.KnowledgeBaseSummary;
import com.dataagent.model.knowledge.KnowledgeChunk;
import com.dataagent.model.knowledge.KnowledgeDocumentDetail;
import com.dataagent.model.knowledge.KnowledgeIndexStatus;
import com.dataagent.model.knowledge.SaveKnowledgeDocumentRequest;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KnowledgeBaseServiceTest {

    @Test
    void boundDocumentsAreReadOnly() {
        InMemoryKnowledgePersistence persistence = new InMemoryKnowledgePersistence();
        KnowledgeBaseService service = new KnowledgeBaseService(persistence.baseService(), persistence.documentService(),
                new MarkdownDocumentChunker(800, 150), inputs -> List.of(new float[]{1}), new RecordingIndexStore());
        UUID user = UUID.randomUUID();
        UUID kb = service.createKnowledgeBase(user, new CreateKnowledgeBaseRequest("指标", "")).id();
        SaveKnowledgeDocumentRequest body = new SaveKnowledgeDocumentRequest("GMV", "原文");
        KnowledgeDocumentDetail manual = service.createDocument(user, kb, body);
        assertNull(manual.source());
        persistence.docs.get(manual.id()).setSourceType("FEISHU");
        assertEquals("FEISHU", service.getDocument(user, kb, manual.id()).source().type());
        assertThrows(KnowledgeConflictException.class, () -> service.updateDocument(user, kb, manual.id(), body));
    }

    @Test
    void repeatedUpdatesRecomputeEmbeddingsAndReplaceTheSameDocumentChunks() {
        InMemoryKnowledgePersistence persistence = new InMemoryKnowledgePersistence();
        AtomicInteger embedCalls = new AtomicInteger();
        EmbeddingClient embeddingClient = inputs -> {
            embedCalls.incrementAndGet();
            List<float[]> vectors = new ArrayList<>();
            for (int i = 0; i < inputs.size(); i++) {
                vectors.add(new float[]{0.1f, 0.2f});
            }
            return vectors;
        };
        RecordingIndexStore indexStore = new RecordingIndexStore();
        KnowledgeBaseService service = new KnowledgeBaseService(
                persistence.baseService(),
                persistence.documentService(),
                new MarkdownDocumentChunker(800, 150),
                embeddingClient,
                indexStore);

        UUID userId = UUID.randomUUID();
        KnowledgeBaseSummary kb = service.createKnowledgeBase(userId, new CreateKnowledgeBaseRequest("指标库", "口径说明"));

        SaveKnowledgeDocumentRequest request = new SaveKnowledgeDocumentRequest("GMV", "# GMV\n\n成交总额");
        KnowledgeDocumentDetail created = service.createDocument(userId, kb.id(), request);

        assertEquals(KnowledgeIndexStatus.INDEXED, created.indexStatus());
        assertEquals(1, created.chunkCount());
        assertEquals(1, embedCalls.get());
        assertEquals(1, indexStore.replacedCount);

        List<KnowledgeChunk> originalChunks = indexStore.lastChunks;
        assertEquals(1, originalChunks.size());
        assertEquals(created.id() + "#0", originalChunks.get(0).chunkId());

        service.updateDocument(userId, kb.id(), created.id(), request);
        KnowledgeDocumentDetail repeated = service.updateDocument(userId, kb.id(), created.id(), request);

        assertEquals(3, embedCalls.get());
        assertEquals(3, indexStore.replacedCount);
        assertEquals(originalChunks, indexStore.lastChunks);
        assertEquals(created.id(), repeated.id());
        assertEquals(KnowledgeIndexStatus.INDEXED, repeated.indexStatus());
        assertEquals(1, service.listDocuments(userId, kb.id()).size());
    }

    @Test
    void storesTheWholeDocumentHashOnEveryManualChunkAfterCreateAndEdit() {
        InMemoryKnowledgePersistence persistence = new InMemoryKnowledgePersistence();
        RecordingIndexStore index = new RecordingIndexStore();
        KnowledgeBaseService service = new KnowledgeBaseService(persistence.baseService(), persistence.documentService(),
                new MarkdownDocumentChunker(800, 150), inputs -> inputs.stream().map(input -> new float[]{1}).toList(), index);
        UUID user = UUID.randomUUID();
        UUID kb = service.createKnowledgeBase(user, new CreateKnowledgeBaseRequest("指标", "")).id();
        String original = "# GMV\n金额\n\n## 退款\n扣除\n";
        KnowledgeDocumentDetail doc = service.createDocument(user, kb, new SaveKnowledgeDocumentRequest("口径", original));
        String hash = KnowledgeBaseService.sha256Hex(original);
        assertEquals(hash, persistence.docs.get(doc.id()).getContentHash());
        assertEquals(List.of(hash, hash), index.lastChunks.stream().map(KnowledgeChunk::contentHash).toList());

        String edited = original + "以到账时间为准。";
        service.updateDocument(user, kb, doc.id(), new SaveKnowledgeDocumentRequest("口径", edited));
        String updatedHash = KnowledgeBaseService.sha256Hex(edited);
        assertEquals(updatedHash, persistence.docs.get(doc.id()).getContentHash());
        assertEquals(List.of(updatedHash, updatedHash), index.lastChunks.stream().map(KnowledgeChunk::contentHash).toList());
    }

    @Test
    void retriesFailedEmbeddingByUpdatingTheSameDocument() {
        InMemoryKnowledgePersistence persistence = new InMemoryKnowledgePersistence();
        AtomicBoolean shouldFail = new AtomicBoolean(true);
        EmbeddingClient embeddingClient = inputs -> {
            if (shouldFail.get()) {
                throw new IllegalStateException("OpenRouter HTTP 429");
            }
            return List.of(new float[]{0.3f, 0.4f});
        };
        RecordingIndexStore indexStore = new RecordingIndexStore();
        KnowledgeBaseService service = new KnowledgeBaseService(
                persistence.baseService(),
                persistence.documentService(),
                new MarkdownDocumentChunker(800, 150),
                embeddingClient,
                indexStore);

        UUID userId = UUID.randomUUID();
        KnowledgeBaseSummary kb = service.createKnowledgeBase(userId, new CreateKnowledgeBaseRequest("指标库", ""));

        SaveKnowledgeDocumentRequest request = new SaveKnowledgeDocumentRequest("DAU", "# DAU\n\n日活用户");
        KnowledgeDocumentDetail failed = service.createDocument(userId, kb.id(), request);

        assertEquals(KnowledgeIndexStatus.FAILED, failed.indexStatus());
        assertTrue(failed.indexError().contains("429"));
        assertEquals("# DAU\n\n日活用户", service.getDocument(userId, kb.id(), failed.id()).content());

        shouldFail.set(false);
        KnowledgeDocumentDetail retried = service.updateDocument(userId, kb.id(), failed.id(), request);
        assertEquals(KnowledgeIndexStatus.INDEXED, retried.indexStatus());
        assertNotNull(retried.indexedAt());
        assertEquals(1, indexStore.replacedCount);
    }

    @Test
    void enforcesOwnershipAndConflictChecksAndToleratesEsDeleteFailure() {
        InMemoryKnowledgePersistence persistence = new InMemoryKnowledgePersistence();
        RecordingIndexStore indexStore = new RecordingIndexStore();
        indexStore.throwOnDelete = true;
        KnowledgeBaseService service = new KnowledgeBaseService(
                persistence.baseService(),
                persistence.documentService(),
                new MarkdownDocumentChunker(800, 150),
                inputs -> List.of(new float[]{0.1f}),
                indexStore);

        UUID userA = UUID.randomUUID();
        UUID userB = UUID.randomUUID();
        KnowledgeBaseSummary kb = service.createKnowledgeBase(userA, new CreateKnowledgeBaseRequest("指标库", ""));

        assertThrows(KnowledgeConflictException.class,
                () -> service.createKnowledgeBase(userA, new CreateKnowledgeBaseRequest("指标库", "")));
        assertThrows(KnowledgeNotFoundException.class,
                () -> service.listDocuments(userB, kb.id()));

        KnowledgeDocumentDetail doc = service.createDocument(
                userA, kb.id(), new SaveKnowledgeDocumentRequest("空白", "   "));
        assertEquals(0, doc.chunkCount());
        assertEquals(KnowledgeIndexStatus.INDEXED, doc.indexStatus());

        service.deleteDocument(userA, kb.id(), doc.id());
        assertThrows(KnowledgeNotFoundException.class, () -> service.getDocument(userA, kb.id(), doc.id()));
    }
}
