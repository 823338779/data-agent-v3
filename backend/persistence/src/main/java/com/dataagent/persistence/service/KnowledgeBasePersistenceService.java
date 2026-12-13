package com.dataagent.persistence.service;

import com.dataagent.persistence.entity.KnowledgeBaseEntity;
import com.dataagent.persistence.mapper.KnowledgeBaseMapper;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** 知识库实体持久化服务，所有操作按账号隔离。 */
@Service
public class KnowledgeBasePersistenceService {

    private final KnowledgeBaseMapper mapper;

    public KnowledgeBasePersistenceService(KnowledgeBaseMapper mapper) {
        this.mapper = mapper;
    }

    /** 查询指定账号下所有未删除的知识库。 */
    public List<KnowledgeBaseEntity> listByUser(UUID userId) {
        // 将账号 ID 传给查询语句，保留数据库按更新时间排好的顺序。
        return mapper.listByUser(userId);
    }

    public Optional<KnowledgeBaseEntity> findByIdAndUser(UUID id, UUID userId) {
        return Optional.ofNullable(mapper.findByIdAndUser(id, userId));
    }

    public List<UUID> listActiveIdsByUser(UUID userId) {
        return mapper.listActiveIdsByUser(userId);
    }

    public boolean existsNameForUser(UUID userId, String name, UUID excludeId) {
        return mapper.countByName(userId, name, excludeId) > 0;
    }

    public void insert(KnowledgeBaseEntity entity) {
        mapper.insert(entity);
    }

    public boolean update(KnowledgeBaseEntity entity) {
        return mapper.updateOwned(entity.getId(), entity.getUserId(), entity.getName(), entity.getDescription()) > 0;
    }

    public boolean softDelete(UUID id, UUID userId) {
        return mapper.softDeleteOwned(id, userId) > 0;
    }
}
