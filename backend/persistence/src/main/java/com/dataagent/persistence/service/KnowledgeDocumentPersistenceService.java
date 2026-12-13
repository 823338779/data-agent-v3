package com.dataagent.persistence.service;

import com.dataagent.model.knowledge.KnowledgeBaseDocumentCountRow;
import com.dataagent.model.knowledge.KnowledgeDocumentVersion;
import com.dataagent.model.knowledge.KnowledgeIndexStatus;
import com.dataagent.model.knowledge.KnowledgeSyncTarget;
import com.dataagent.persistence.entity.KnowledgeDocumentEntity;
import com.dataagent.persistence.entity.KnowledgeDocumentSourceEntity;
import com.dataagent.persistence.mapper.KnowledgeDocumentMapper;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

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

    /** 批量统计指定账号在各知识库中的未删除文档数。 */
    public Map<UUID, Long> countByKnowledgeBaseIds(UUID userId, Collection<UUID> kbIds) {
        // 没有待统计的知识库时，跳过需要 IN 条件的查询。
        if (kbIds == null || kbIds.isEmpty()) {
            // 空映射表示没有任何知识库的统计结果。
            return Map.of();
        }
        // 用知识库 ID 作键，方便组装摘要时直接查到文档数。
        Map<UUID, Long> counts = new HashMap<>();
        // 让数据库按知识库分组计数，无需读取文档正文。
        List<KnowledgeBaseDocumentCountRow> rows = mapper.countByKnowledgeBaseIds(userId, kbIds);
        // 每一行对应一个至少有一篇未删除文档的知识库。
        for (KnowledgeBaseDocumentCountRow row : rows) {
            // 将该组的文档数放到对应的知识库 ID 下。
            counts.put(row.getKnowledgeBaseId(), row.getDocCount());
        }
        // 只返回查到的分组，未出现的知识库由调用方按 0 篇处理。
        return counts;
    }

    public Set<KnowledgeDocumentVersion> findSearchableVersions(UUID userId, Collection<UUID> ids) {
        return ids.isEmpty() ? Set.of() : mapper.findSearchableVersions(userId, ids);
    }

    public Set<UUID> findActiveDocumentIds(UUID userId, Collection<UUID> candidateIds) {
        return findSearchableVersions(userId, candidateIds).stream()
                .map(KnowledgeDocumentVersion::documentId).collect(Collectors.toSet());
    }

    public Optional<KnowledgeDocumentEntity> findByIdAndUser(UUID id, UUID knowledgeBaseId, UUID userId) {
        return Optional.ofNullable(mapper.findByIdAndUser(id, knowledgeBaseId, userId));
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

    public void insertSource(KnowledgeDocumentSourceEntity source) {
        mapper.insertSource(source);
    }

    public Optional<KnowledgeDocumentSourceEntity> lockSource(KnowledgeSyncTarget target, boolean nowait) {
        return Optional.ofNullable(mapper.lockSource(target, nowait));
    }

    public List<KnowledgeSyncTarget> listSyncTargets() {
        return mapper.listSyncTargets();
    }

    public void updateReadError(KnowledgeSyncTarget target, String error) {
        mapper.updateReadError(target, error);
    }

    @Transactional
    public boolean softDelete(UUID id, UUID knowledgeBaseId, UUID userId) {
        mapper.deleteSources(userId, knowledgeBaseId, id);
        return mapper.softDeleteOwned(id, knowledgeBaseId, userId) > 0;
    }

    @Transactional
    public void softDeleteByKnowledgeBase(UUID knowledgeBaseId, UUID userId) {
        mapper.deleteSources(userId, knowledgeBaseId, null);
        mapper.softDeleteByKnowledgeBase(knowledgeBaseId, userId);
    }
}
