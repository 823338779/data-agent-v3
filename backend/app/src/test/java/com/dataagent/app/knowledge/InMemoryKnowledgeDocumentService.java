package com.dataagent.app.knowledge;

import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import com.dataagent.model.knowledge.KnowledgeDocumentVersion;
import com.dataagent.model.knowledge.KnowledgeIndexStatus;
import com.dataagent.model.knowledge.KnowledgeSyncTarget;
import com.dataagent.persistence.entity.KnowledgeDocumentEntity;
import com.dataagent.persistence.entity.KnowledgeDocumentSourceEntity;
import com.dataagent.persistence.service.KnowledgeDocumentPersistenceService;

/** 测试用内存知识文档持久化替身。 */
final class InMemoryKnowledgeDocumentService extends KnowledgeDocumentPersistenceService {
    private final Map<UUID, KnowledgeDocumentEntity> docs;

    private final Map<UUID, KnowledgeDocumentSourceEntity> sources = new HashMap<>();
    int lookupCount;
    int contentUpdates;

    @Override
    public void insertSource(KnowledgeDocumentSourceEntity source) {
        sources.put(source.documentId(), source);
        KnowledgeDocumentEntity doc = docs.get(source.documentId());
        doc.setSourceType(source.sourceType());
        doc.setSourceUrl(source.sourceUrl());
        doc.setReadError(source.readError());
    }

    @Override
    public Optional<KnowledgeDocumentSourceEntity> lockSource(KnowledgeSyncTarget target, boolean nowait) {
        return findByIdAndUser(target.documentId(), target.knowledgeBaseId(), target.userId())
                .map(doc -> sources.get(doc.getId()));
    }

    @Override
    public void updateReadError(KnowledgeSyncTarget target, String error) {
        KnowledgeDocumentSourceEntity source = sources.get(target.documentId());
        insertSource(new KnowledgeDocumentSourceEntity(source.documentId(), source.knowledgeBaseId(),
                source.sourceType(), source.externalId(), source.sourceUrl(), error));
    }

    static InMemoryKnowledgeDocumentService indexed(UUID userId, UUID kbId, UUID... ids) {
        InMemoryKnowledgeDocumentService service = new InMemoryKnowledgeDocumentService(new HashMap<>());
        for (UUID id : ids) {
            KnowledgeDocumentEntity doc = new KnowledgeDocumentEntity();
            doc.setId(id);
            doc.setKnowledgeBaseId(kbId);
            doc.setUserId(userId);
            doc.setIndexStatus("INDEXED");
            doc.setContentHash("current");
            service.insert(doc);
        }
        return service;
    }

    @Override
    public Set<KnowledgeDocumentVersion> findSearchableVersions(UUID userId, Collection<UUID> ids) {
        lookupCount++;
        return docs.values().stream()
                .filter(doc -> userId.equals(doc.getUserId()) && ids.contains(doc.getId()) && !doc.getDeleted())
                .filter(doc -> KnowledgeIndexStatus.INDEXED.name().equals(doc.getIndexStatus()))
                .map(doc -> new KnowledgeDocumentVersion(doc.getId(), doc.getKnowledgeBaseId(), doc.getContentHash()))
                .collect(Collectors.toSet());
    }

    InMemoryKnowledgeDocumentService(Map<UUID, KnowledgeDocumentEntity> docs) {
        super(null);
        this.docs = docs;
    }

    @Override
    public List<KnowledgeDocumentEntity> listByKnowledgeBase(UUID userId, UUID knowledgeBaseId) {
        return docs.values().stream()
                .filter(doc -> userId.equals(doc.getUserId())
                        && knowledgeBaseId.equals(doc.getKnowledgeBaseId())
                        && !Boolean.TRUE.equals(doc.getDeleted()))
                .toList();
    }

    @Override
    public Map<UUID, Long> countByKnowledgeBaseIds(UUID userId, Collection<UUID> kbIds) {
        Map<UUID, Long> counts = new HashMap<>();
        for (KnowledgeDocumentEntity doc : docs.values()) {
            if (userId.equals(doc.getUserId()) && !Boolean.TRUE.equals(doc.getDeleted())
                    && kbIds.contains(doc.getKnowledgeBaseId())) {
                counts.merge(doc.getKnowledgeBaseId(), 1L, Long::sum);
            }
        }
        return counts;
    }

    @Override
    public Optional<KnowledgeDocumentEntity> findByIdAndUser(UUID id, UUID knowledgeBaseId, UUID userId) {
        KnowledgeDocumentEntity doc = docs.get(id);
        if (doc == null || !knowledgeBaseId.equals(doc.getKnowledgeBaseId())
                || !userId.equals(doc.getUserId()) || Boolean.TRUE.equals(doc.getDeleted())) {
            return Optional.empty();
        }
        return Optional.of(doc);
    }

    @Override
    public void insert(KnowledgeDocumentEntity entity) {
        Instant now = Instant.now();
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        entity.setDeleted(Boolean.FALSE);
        docs.put(entity.getId(), entity);
    }

    @Override
    public boolean update(KnowledgeDocumentEntity entity) {
        KnowledgeDocumentEntity existing = docs.get(entity.getId());
        if (existing == null || !entity.getUserId().equals(existing.getUserId()) || Boolean.TRUE.equals(existing.getDeleted())) {
            return false;
        }
        contentUpdates++;
        existing.setTitle(entity.getTitle());
        existing.setContent(entity.getContent());
        existing.setContentHash(entity.getContentHash());
        existing.setIndexStatus(entity.getIndexStatus());
        existing.setChunkCount(entity.getChunkCount());
        existing.setIndexError(entity.getIndexError());
        existing.setUpdatedAt(Instant.now());
        return true;
    }

    @Override
    public void updateIndexState(UUID id, UUID userId, KnowledgeIndexStatus status, int chunkCount,
            String indexError, Instant indexedAt) {
        KnowledgeDocumentEntity existing = docs.get(id);
        if (existing != null && userId.equals(existing.getUserId())) {
            existing.setIndexStatus(status.name());
            existing.setChunkCount(chunkCount);
            existing.setIndexError(indexError);
            existing.setIndexedAt(indexedAt);
            existing.setUpdatedAt(Instant.now());
        }
    }

    @Override
    public boolean softDelete(UUID id, UUID knowledgeBaseId, UUID userId) {
        KnowledgeDocumentEntity existing = docs.get(id);
        if (existing == null || !knowledgeBaseId.equals(existing.getKnowledgeBaseId())
                || !userId.equals(existing.getUserId()) || Boolean.TRUE.equals(existing.getDeleted())) {
            return false;
        }
        existing.setDeleted(Boolean.TRUE);
        existing.setDeletedAt(Instant.now());
        return true;
    }

    @Override
    public void softDeleteByKnowledgeBase(UUID knowledgeBaseId, UUID userId) {
        for (KnowledgeDocumentEntity doc : docs.values()) {
            if (knowledgeBaseId.equals(doc.getKnowledgeBaseId()) && userId.equals(doc.getUserId())) {
                doc.setDeleted(Boolean.TRUE);
                doc.setDeletedAt(Instant.now());
            }
        }
    }
}
