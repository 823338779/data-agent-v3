package com.dataagent.app.knowledge;

import java.util.List;
import java.util.UUID;

import com.dataagent.persistence.service.KnowledgeBasePersistenceService;

/** 测试用知识库持久化替身。 */
final class StubKnowledgeBasePersistenceService extends KnowledgeBasePersistenceService {
    private final List<UUID> activeIds;

    StubKnowledgeBasePersistenceService(List<UUID> activeIds) {
        super(null, null);
        this.activeIds = activeIds;
    }

    @Override
    public List<UUID> listActiveIdsByUser(UUID userId) {
        return activeIds;
    }
}
