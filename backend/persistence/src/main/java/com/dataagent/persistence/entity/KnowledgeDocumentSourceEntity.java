package com.dataagent.persistence.entity;

import java.util.UUID;

public record KnowledgeDocumentSourceEntity(UUID documentId, UUID knowledgeBaseId, String sourceType,
        String externalId, String sourceUrl, String readError) {
}
