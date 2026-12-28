package com.dataagent.persistence.service;

import com.dataagent.model.knowledge.KnowledgeIndexStatus;
import com.dataagent.persistence.entity.KnowledgeBaseEntity;
import com.dataagent.persistence.entity.KnowledgeDocumentEntity;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KnowledgePersistenceServiceTest {

    @Test
    void knowledgeBaseWrappersEnforceUserOwnershipLockingAndCaseInsensitiveUniqueness() {
        InMemoryKnowledgeStore store = new InMemoryKnowledgeStore();
        KnowledgeBasePersistenceService kbService = new KnowledgeBasePersistenceService(
                store.knowledgeBaseMapper(), new KnowledgeDocumentPersistenceService(store.knowledgeDocumentMapper()));

        UUID userA = UUID.randomUUID();
        KnowledgeBaseEntity kb = new KnowledgeBaseEntity();
        kb.setId(UUID.randomUUID());
        kb.setUserId(userA);
        kb.setName("指标口径库");
        kb.setDescription("核心指标定义");
        store.baseLookupResult = kb;
        store.baseCountResult = 1L;

        kbService.insert(kb);
        assertTrue(kbService.findByIdAndUser(kb.getId(), userA).isPresent());
        assertTrue(kbService.existsNameForUser(userA, "指标口径库", kb.getId()));
        assertEquals(List.of(kb.getId()), kbService.listActiveIdsByUser(userA));
        assertTrue(kbService.update(kb));
        assertTrue(kbService.softDelete(kb.getId(), userA));

        assertTrue(store.baseSqlSegments.stream().anyMatch(sql -> sql.contains("user_id") && sql.contains("lower(name) = lower")));
        assertTrue(store.baseSqlSegments.stream().anyMatch(sql -> sql.contains("FOR UPDATE")));
        assertTrue(store.documentSetClauses.stream().anyMatch(set -> set.contains("is_deleted") && set.contains("source_type")));
    }

    @Test
    void documentWrappersExcludeContentInSummariesAndClearSourceOnSoftDelete() {
        InMemoryKnowledgeStore store = new InMemoryKnowledgeStore();
        KnowledgeDocumentPersistenceService docService = new KnowledgeDocumentPersistenceService(store.knowledgeDocumentMapper());

        UUID userId = UUID.randomUUID();
        UUID kbId = UUID.randomUUID();
        KnowledgeDocumentEntity doc = new KnowledgeDocumentEntity();
        doc.setId(UUID.randomUUID());
        doc.setUserId(userId);
        doc.setKnowledgeBaseId(kbId);
        doc.setTitle("GMV 口径");
        doc.setContent("# GMV");
        doc.setContentHash("hash-1");
        doc.setIndexStatus(KnowledgeIndexStatus.PENDING.name());
        doc.setChunkCount(0);
        store.documentLookupResult = doc;

        docService.insert(doc);
        assertEquals(1, docService.listByKnowledgeBase(userId, kbId).size());
        assertFalse(store.documentSelectColumns.get(0).contains("content,"));
        assertTrue(store.documentSelectColumns.get(0).contains("title"));

        docService.updateIndexState(doc.getId(), userId, KnowledgeIndexStatus.INDEXED, 3, null, Instant.EPOCH);
        assertTrue(docService.softDelete(doc.getId(), kbId, userId));
        Map<UUID, Long> counts = docService.countByKnowledgeBaseIds(userId, List.of(kbId));
        assertEquals(2L, counts.get(kbId));
        assertTrue(store.documentSetClauses.stream().anyMatch(set -> set.contains("index_status") && set.contains("indexed_at")));
        assertTrue(store.documentSetClauses.stream().anyMatch(set -> set.contains("is_deleted") && set.contains("external_id")));
    }
}
