package com.dataagent.persistence.service;

import com.baomidou.mybatisplus.extension.toolkit.ChainWrappers;
import com.dataagent.model.knowledge.KnowledgeBaseDocumentCountRow;
import com.dataagent.model.knowledge.KnowledgeDocumentVersion;
import com.dataagent.model.knowledge.KnowledgeIndexStatus;
import com.dataagent.model.knowledge.KnowledgeSyncTarget;
import com.dataagent.persistence.entity.KnowledgeDocumentEntity;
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
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** Markdown 知识文档持久化服务，所有操作按账号隔离。 */
@Service
@RequiredArgsConstructor
public class KnowledgeDocumentPersistenceService {

    private final KnowledgeDocumentMapper mapper;

    public List<KnowledgeDocumentEntity> listByKnowledgeBase(UUID userId, UUID knowledgeBaseId) {
        return ChainWrappers.lambdaQueryChain(mapper)
                .select(KnowledgeDocumentEntity.class, info -> !"content".equals(info.getProperty()))
                .eq(KnowledgeDocumentEntity::getUserId, userId)
                .eq(KnowledgeDocumentEntity::getKnowledgeBaseId, knowledgeBaseId)
                .orderByDesc(KnowledgeDocumentEntity::getUpdatedAt)
                .list();
    }

    /** 批量统计指定账号在各知识库中的未删除文档数。 */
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

    public Set<KnowledgeDocumentVersion> findSearchableVersions(UUID userId, Collection<UUID> ids) {
        return ids.isEmpty() ? Set.of() : mapper.findSearchableVersions(userId, ids);
    }

    public Set<UUID> findActiveDocumentIds(UUID userId, Collection<UUID> candidateIds) {
        return findSearchableVersions(userId, candidateIds).stream()
                .map(KnowledgeDocumentVersion::documentId).collect(Collectors.toSet());
    }

    public Optional<KnowledgeDocumentEntity> findByIdAndUser(UUID id, UUID knowledgeBaseId, UUID userId) {
        return ChainWrappers.lambdaQueryChain(mapper)
                .eq(KnowledgeDocumentEntity::getId, id)
                .eq(KnowledgeDocumentEntity::getKnowledgeBaseId, knowledgeBaseId)
                .eq(KnowledgeDocumentEntity::getUserId, userId)
                .oneOpt();
    }

    public void insert(KnowledgeDocumentEntity entity) {
        mapper.insert(entity);
    }

    public boolean update(KnowledgeDocumentEntity entity) {
        return ChainWrappers.lambdaUpdateChain(mapper)
                .eq(KnowledgeDocumentEntity::getId, entity.getId())
                .eq(KnowledgeDocumentEntity::getKnowledgeBaseId, entity.getKnowledgeBaseId())
                .eq(KnowledgeDocumentEntity::getUserId, entity.getUserId())
                .set(KnowledgeDocumentEntity::getTitle, entity.getTitle())
                .set(KnowledgeDocumentEntity::getContent, entity.getContent())
                .set(KnowledgeDocumentEntity::getContentHash, entity.getContentHash())
                .set(KnowledgeDocumentEntity::getIndexStatus, entity.getIndexStatus())
                .set(KnowledgeDocumentEntity::getChunkCount, entity.getChunkCount() == null ? 0 : entity.getChunkCount())
                .set(KnowledgeDocumentEntity::getIndexError, entity.getIndexError())
                .update();
    }

    public void updateIndexState(UUID id, UUID userId, KnowledgeIndexStatus status, int chunkCount,
            String indexError, Instant indexedAt) {
        ChainWrappers.lambdaUpdateChain(mapper)
                .eq(KnowledgeDocumentEntity::getId, id)
                .eq(KnowledgeDocumentEntity::getUserId, userId)
                .set(KnowledgeDocumentEntity::getIndexStatus, status.name())
                .set(KnowledgeDocumentEntity::getChunkCount, chunkCount)
                .set(KnowledgeDocumentEntity::getIndexError, indexError)
                .set(KnowledgeDocumentEntity::getIndexedAt, indexedAt)
                .update();
    }

    public Optional<KnowledgeDocumentEntity> lockFeishuDocument(KnowledgeSyncTarget target, boolean nowait) {
        return Optional.ofNullable(mapper.lockFeishuDocument(target, nowait));
    }

    public List<KnowledgeSyncTarget> listSyncTargets() {
        return mapper.listSyncTargets();
    }

    public void updateReadError(KnowledgeSyncTarget target, String error) {
        ChainWrappers.lambdaUpdateChain(mapper)
                .eq(KnowledgeDocumentEntity::getUserId, target.userId())
                .eq(KnowledgeDocumentEntity::getKnowledgeBaseId, target.knowledgeBaseId())
                .eq(KnowledgeDocumentEntity::getId, target.documentId())
                .eq(KnowledgeDocumentEntity::getSourceType, "FEISHU")
                .set(KnowledgeDocumentEntity::getReadError, error)
                .update();
    }

    public boolean softDelete(UUID id, UUID knowledgeBaseId, UUID userId) {
        return ChainWrappers.lambdaUpdateChain(mapper)
                .eq(KnowledgeDocumentEntity::getId, id)
                .eq(KnowledgeDocumentEntity::getKnowledgeBaseId, knowledgeBaseId)
                .eq(KnowledgeDocumentEntity::getUserId, userId)
                .set(KnowledgeDocumentEntity::getDeleted, true)
                .set(KnowledgeDocumentEntity::getSourceType, null)
                .set(KnowledgeDocumentEntity::getExternalId, null)
                .set(KnowledgeDocumentEntity::getSourceUrl, null)
                .set(KnowledgeDocumentEntity::getReadError, null)
                .update();
    }

    public void softDeleteByKnowledgeBase(UUID knowledgeBaseId, UUID userId) {
        ChainWrappers.lambdaUpdateChain(mapper)
                .eq(KnowledgeDocumentEntity::getKnowledgeBaseId, knowledgeBaseId)
                .eq(KnowledgeDocumentEntity::getUserId, userId)
                .set(KnowledgeDocumentEntity::getDeleted, true)
                .set(KnowledgeDocumentEntity::getSourceType, null)
                .set(KnowledgeDocumentEntity::getExternalId, null)
                .set(KnowledgeDocumentEntity::getSourceUrl, null)
                .set(KnowledgeDocumentEntity::getReadError, null)
                .update();
    }
}
