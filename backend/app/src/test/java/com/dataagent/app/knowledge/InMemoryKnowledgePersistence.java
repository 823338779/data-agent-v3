package com.dataagent.app.knowledge;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import com.dataagent.persistence.entity.KnowledgeBaseEntity;
import com.dataagent.persistence.entity.KnowledgeDocumentEntity;
import com.dataagent.persistence.service.KnowledgeBasePersistenceService;

/** Task 5 测试用内存知识库与文档持久化替身。 */
final class InMemoryKnowledgePersistence {
    final Map<UUID, KnowledgeBaseEntity> bases = new HashMap<>();
    final Map<UUID, KnowledgeDocumentEntity> docs = new HashMap<>();

    private final InMemoryKnowledgeDocumentService documents = new InMemoryKnowledgeDocumentService(docs);

    KnowledgeBasePersistenceService baseService() {
        return new InMemoryKnowledgeBaseService(bases, documentService());
    }

    InMemoryKnowledgeDocumentService documentService() {
        return documents;
    }
}
