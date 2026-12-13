package com.dataagent.model.knowledge;

import java.util.UUID;

public record KnowledgeSyncTarget(UUID userId, UUID knowledgeBaseId, UUID documentId) {
}
