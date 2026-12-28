package com.dataagent.persistence.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.toolkit.ChainWrappers;
import com.dataagent.persistence.entity.KnowledgeBaseEntity;
import com.dataagent.persistence.mapper.KnowledgeBaseMapper;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 知识库实体持久化服务，所有操作按账号隔离。 */
@Service
@RequiredArgsConstructor
public class KnowledgeBasePersistenceService {
    private static final String FOR_UPDATE = "FOR UPDATE";

    private final KnowledgeBaseMapper mapper;
    private final KnowledgeDocumentPersistenceService documents;

    /** 查询指定账号下所有未删除的知识库。 */
    public List<KnowledgeBaseEntity> listByUser(UUID userId) {
        return ChainWrappers.lambdaQueryChain(mapper)
                .eq(KnowledgeBaseEntity::getUserId, userId)
                .orderByDesc(KnowledgeBaseEntity::getUpdatedAt)
                .list();
    }

    public Optional<KnowledgeBaseEntity> findByIdAndUser(UUID id, UUID userId) {
        return ChainWrappers.lambdaQueryChain(mapper)
                .eq(KnowledgeBaseEntity::getId, id)
                .eq(KnowledgeBaseEntity::getUserId, userId)
                .oneOpt();
    }

    public List<UUID> listActiveIdsByUser(UUID userId) {
        return ChainWrappers.lambdaQueryChain(mapper)
                .select(KnowledgeBaseEntity::getId)
                .eq(KnowledgeBaseEntity::getUserId, userId)
                .orderByDesc(KnowledgeBaseEntity::getUpdatedAt)
                .list()
                .stream()
                .map(KnowledgeBaseEntity::getId)
                .toList();
    }

    public boolean existsNameForUser(UUID userId, String name, UUID excludeId) {
        return ChainWrappers.lambdaQueryChain(mapper)
                .eq(KnowledgeBaseEntity::getUserId, userId)
                .ne(excludeId != null, KnowledgeBaseEntity::getId, excludeId)
                .apply("lower(name) = lower({0})", name)
                .exists();
    }

    public void insert(KnowledgeBaseEntity entity) {
        mapper.insert(entity);
    }

    public boolean update(KnowledgeBaseEntity entity) {
        return ChainWrappers.lambdaUpdateChain(mapper)
                .eq(KnowledgeBaseEntity::getId, entity.getId())
                .eq(KnowledgeBaseEntity::getUserId, entity.getUserId())
                .set(KnowledgeBaseEntity::getName, entity.getName())
                .set(KnowledgeBaseEntity::getDescription, entity.getDescription())
                .update();
    }

    public Optional<KnowledgeBaseEntity> lockOwned(UUID kbId, UUID userId) {
        return ChainWrappers.lambdaQueryChain(mapper)
                .eq(KnowledgeBaseEntity::getId, kbId)
                .eq(KnowledgeBaseEntity::getUserId, userId)
                .last(FOR_UPDATE)
                .oneOpt();
    }

    @Transactional
    public boolean softDelete(UUID id, UUID userId) {
        if (lockOwned(id, userId).isEmpty()) {
            return false;
        }
        documents.softDeleteByKnowledgeBase(id, userId);
        return mapper.delete(Wrappers.<KnowledgeBaseEntity>lambdaQuery()
                .eq(KnowledgeBaseEntity::getId, id)
                .eq(KnowledgeBaseEntity::getUserId, userId)) > 0;
    }
}
