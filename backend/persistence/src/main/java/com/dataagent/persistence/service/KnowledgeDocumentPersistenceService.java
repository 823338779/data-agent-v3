package com.dataagent.persistence.service;

import com.dataagent.model.knowledge.KnowledgeBaseDocumentCountRow;
import com.dataagent.model.knowledge.KnowledgeIndexStatus;
import com.dataagent.persistence.entity.KnowledgeDocumentEntity;
import com.dataagent.persistence.mapper.KnowledgeDocumentMapper;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** Markdown 知识文档持久化服务，所有操作按账号隔离。 */
@Service
public class KnowledgeDocumentPersistenceService {

    private final KnowledgeDocumentMapper mapper;

    public KnowledgeDocumentPersistenceService(KnowledgeDocumentMapper mapper) {
        this.mapper = mapper;
    }

    public List<KnowledgeDocumentEntity> listByKnowledgeBase(UUID userId, UUID knowledgeBaseId) {
        return mapper.listSummariesByKnowledgeBase(userId, knowledgeBaseId);
    }

    public Map<UUID, Long> countByKnowledgeBaseIds(UUID userId, Collection<UUID> kbIds) {
        if (kbIds == null || kbIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, Long> counts = new HashMap<>();
        List<KnowledgeBaseDocumentCountRow> rows = mapper.countByKnowledgeBaseIds(userId, kbIds);
        for (KnowledgeBaseDocumentCountRow row : rows) {
            counts.put(row.getKnowledgeBaseId(), row.getDocCount());
        }
        return counts;
    }

    public Optional<KnowledgeDocumentEntity> findByIdAndUser(UUID id, UUID knowledgeBaseId, UUID userId) {
        return Optional.ofNullable(mapper.findByIdAndUser(id, knowledgeBaseId, userId));
    }

    public Set<UUID> findActiveDocumentIds(UUID userId, Collection<UUID> candidateIds) {
        if (candidateIds == null || candidateIds.isEmpty()) {
            return Set.of();
        }
        return new HashSet<>(mapper.findActiveIds(userId, candidateIds));
    }

    public void insert(KnowledgeDocumentEntity entity) {
        mapper.insert(entity);
    }

    public boolean update(KnowledgeDocumentEntity entity) {
        return mapper.updateContentAndStatus(
                entity.getId(),
                entity.getKnowledgeBaseId(),
                entity.getUserId(),
                entity.getTitle(),
                entity.getContent(),
                entity.getContentHash(),
                entity.getIndexStatus(),
                entity.getChunkCount() == null ? 0 : entity.getChunkCount(),
                entity.getIndexError()) > 0;
    }

    public void updateIndexState(UUID id, UUID userId, KnowledgeIndexStatus status, int chunkCount,
            String indexError, Instant indexedAt) {
        mapper.updateIndexState(id, userId, status.name(), chunkCount, indexError, indexedAt);
    }

    public boolean softDelete(UUID id, UUID knowledgeBaseId, UUID userId) {
        return mapper.softDeleteOwned(id, knowledgeBaseId, userId) > 0;
    }

    public void softDeleteByKnowledgeBase(UUID knowledgeBaseId, UUID userId) {
        mapper.softDeleteByKnowledgeBase(knowledgeBaseId, userId);
    }
}
