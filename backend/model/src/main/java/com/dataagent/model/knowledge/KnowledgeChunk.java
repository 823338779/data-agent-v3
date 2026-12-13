package com.dataagent.model.knowledge;

import java.util.UUID;

/** 切分后待写入 Elasticsearch 的 Markdown 知识片段。 */
public record KnowledgeChunk(
        String chunkId,
        UUID userId,
        UUID knowledgeBaseId,
        String knowledgeBaseName,
        UUID documentId,
        String documentTitle,
        String headingPath,
        int chunkIndex,
        String content,
        String contentHash) {

    public static String buildChunkId(UUID documentId, int chunkIndex) {
        return documentId + "#" + chunkIndex;
    }
}
