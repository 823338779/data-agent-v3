package com.dataagent.persistence.service;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.dataagent.model.knowledge.KnowledgeIndexStatus;
import com.dataagent.persistence.entity.KnowledgeBaseEntity;
import com.dataagent.persistence.entity.KnowledgeDocumentEntity;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KnowledgePersistenceServiceTest {

    @Test
    void knowledgeBaseOwnershipAndCaseInsensitiveUniqueness() {
        InMemoryKnowledgeStore store = new InMemoryKnowledgeStore();
        KnowledgeBasePersistenceService kbService = new KnowledgeBasePersistenceService(
                store.knowledgeBaseMapper(), new KnowledgeDocumentPersistenceService(store.knowledgeDocumentMapper()));

        UUID userA = UUID.randomUUID();
        UUID userB = UUID.randomUUID();

        KnowledgeBaseEntity kb = new KnowledgeBaseEntity();
        kb.setId(UUID.randomUUID());
        kb.setUserId(userA);
        kb.setName("指标口径库");
        kb.setDescription("核心指标定义");
        kbService.insert(kb);

        assertTrue(kbService.findByIdAndUser(kb.getId(), userA).isPresent());
        assertTrue(kbService.findByIdAndUser(kb.getId(), userB).isEmpty());
        assertTrue(kbService.existsNameForUser(userA, "指标口径库", null));
        assertFalse(kbService.existsNameForUser(userA, "指标口径库", kb.getId()));
        assertFalse(kbService.existsNameForUser(userB, "指标口径库", null));
        assertEquals(List.of(kb.getId()), kbService.listActiveIdsByUser(userA));

        assertTrue(kbService.softDelete(kb.getId(), userA));
        assertTrue(kbService.findByIdAndUser(kb.getId(), userA).isEmpty());
        assertFalse(kbService.existsNameForUser(userA, "指标口径库", null));
    }

    @Test
    void documentLifecycleAndSoftDeletion() {
        InMemoryKnowledgeStore store = new InMemoryKnowledgeStore();
        KnowledgeDocumentPersistenceService docService = new KnowledgeDocumentPersistenceService(store.knowledgeDocumentMapper());

        UUID userId = UUID.randomUUID();
        UUID otherUser = UUID.randomUUID();
        UUID kbId = UUID.randomUUID();

        KnowledgeDocumentEntity doc1 = new KnowledgeDocumentEntity();
        doc1.setId(UUID.randomUUID());
        doc1.setUserId(userId);
        doc1.setKnowledgeBaseId(kbId);
        doc1.setTitle("GMV 口径");
        doc1.setContent("# GMV\n\n成交金额");
        doc1.setContentHash("hash-1");
        doc1.setIndexStatus(KnowledgeIndexStatus.PENDING.name());
        doc1.setChunkCount(0);
        docService.insert(doc1);

        KnowledgeDocumentEntity doc2 = new KnowledgeDocumentEntity();
        doc2.setId(UUID.randomUUID());
        doc2.setUserId(userId);
        doc2.setKnowledgeBaseId(kbId);
        doc2.setTitle("UV 口径");
        doc2.setContent("# UV\n\n独立访客");
        doc2.setContentHash("hash-2");
        doc2.setIndexStatus(KnowledgeIndexStatus.INDEXED.name());
        doc2.setChunkCount(1);
        docService.insert(doc2);

        Instant indexedAt = Instant.parse("2026-12-12T05:00:00Z");
        docService.updateIndexState(doc1.getId(), userId, KnowledgeIndexStatus.INDEXED, 3, null, indexedAt);
        KnowledgeDocumentEntity reloaded = docService.findByIdAndUser(doc1.getId(), kbId, userId).orElseThrow();
        assertEquals(KnowledgeIndexStatus.INDEXED.name(), reloaded.getIndexStatus());
        assertEquals(3, reloaded.getChunkCount());
        assertTrue(docService.findByIdAndUser(doc1.getId(), kbId, otherUser).isEmpty());

        Map<UUID, Long> counts = docService.countByKnowledgeBaseIds(userId, List.of(kbId));
        assertEquals(2L, counts.get(kbId));

        assertTrue(docService.softDelete(doc2.getId(), kbId, userId));
        assertTrue(docService.findByIdAndUser(doc2.getId(), kbId, userId).isEmpty());
        assertEquals(1L, docService.countByKnowledgeBaseIds(userId, List.of(kbId)).get(kbId));
    }
}
