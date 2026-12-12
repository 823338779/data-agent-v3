package com.dataagent.app.knowledge;

import java.util.Collection;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import com.dataagent.persistence.service.KnowledgeDocumentPersistenceService;

/** 测试用知识文档持久化替身。 */
final class StubKnowledgeDocumentPersistenceService extends KnowledgeDocumentPersistenceService {
    private final Set<UUID> activeIds;

    StubKnowledgeDocumentPersistenceService(Set<UUID> activeIds) {
        super(null);
        this.activeIds = activeIds;
    }

    @Override
    public Set<UUID> findActiveDocumentIds(UUID userId, Collection<UUID> candidateIds) {
        Set<UUID> matched = new HashSet<>();
        for (UUID id : candidateIds) {
            if (activeIds.contains(id)) {
                matched.add(id);
            }
        }
        return matched;
    }
}
