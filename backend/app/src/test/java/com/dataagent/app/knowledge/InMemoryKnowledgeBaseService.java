package com.dataagent.app.knowledge;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.dataagent.persistence.entity.KnowledgeBaseEntity;
import com.dataagent.persistence.service.KnowledgeBasePersistenceService;
import com.dataagent.persistence.service.KnowledgeDocumentPersistenceService;

/** 测试用内存知识库持久化替身。 */
final class InMemoryKnowledgeBaseService extends KnowledgeBasePersistenceService {
    private final Map<UUID, KnowledgeBaseEntity> bases;

    private final KnowledgeDocumentPersistenceService documents;

    InMemoryKnowledgeBaseService(Map<UUID, KnowledgeBaseEntity> bases, KnowledgeDocumentPersistenceService documents) {
        super(null, documents);
        this.documents = documents;
        this.bases = bases;
    }

    @Override
    public List<KnowledgeBaseEntity> listByUser(UUID userId) {
        return bases.values().stream()
                .filter(kb -> userId.equals(kb.getUserId()) && !Boolean.TRUE.equals(kb.getDeleted()))
                .toList();
    }

    @Override
    public Optional<KnowledgeBaseEntity> findByIdAndUser(UUID id, UUID userId) {
        KnowledgeBaseEntity kb = bases.get(id);
        if (kb == null || !userId.equals(kb.getUserId()) || Boolean.TRUE.equals(kb.getDeleted())) {
            return Optional.empty();
        }
        return Optional.of(kb);
    }

    @Override
    public boolean existsNameForUser(UUID userId, String name, UUID excludeId) {
        return bases.values().stream()
                .filter(kb -> userId.equals(kb.getUserId()) && !Boolean.TRUE.equals(kb.getDeleted()))
                .filter(kb -> kb.getName().equalsIgnoreCase(name))
                .anyMatch(kb -> excludeId == null || !excludeId.equals(kb.getId()));
    }

    @Override
    public void insert(KnowledgeBaseEntity entity) {
        Instant now = Instant.now();
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        entity.setDeleted(Boolean.FALSE);
        bases.put(entity.getId(), entity);
    }

    @Override
    public boolean update(KnowledgeBaseEntity entity) {
        KnowledgeBaseEntity existing = bases.get(entity.getId());
        if (existing == null || !entity.getUserId().equals(existing.getUserId()) || Boolean.TRUE.equals(existing.getDeleted())) {
            return false;
        }
        existing.setName(entity.getName());
        existing.setDescription(entity.getDescription());
        existing.setUpdatedAt(Instant.now());
        return true;
    }

    @Override
    public Optional<KnowledgeBaseEntity> lockOwned(UUID id, UUID userId) {
        return findByIdAndUser(id, userId);
    }

    @Override
    public boolean softDelete(UUID id, UUID userId) {
        KnowledgeBaseEntity existing = bases.get(id);
        if (existing == null || !userId.equals(existing.getUserId()) || Boolean.TRUE.equals(existing.getDeleted())) {
            return false;
        }
        documents.softDeleteByKnowledgeBase(id, userId);
        existing.setDeleted(Boolean.TRUE);
        existing.setDeletedAt(Instant.now());
        return true;
    }
}
