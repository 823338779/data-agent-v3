package com.dataagent.model.knowledge;

import java.util.UUID;

/** 可检索的分块必须匹配所属知识库、文档和当前正文的哈希。 */
public record KnowledgeDocumentVersion(UUID documentId, UUID knowledgeBaseId, String contentHash) {
}
