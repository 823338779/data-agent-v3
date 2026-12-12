package com.dataagent.model.knowledge;

import java.util.List;
import java.util.UUID;

/** 混合检索返回的知识片段命中结果。 */
public record KnowledgeSearchHit(
        String chunkId,
        UUID knowledgeBaseId,
        String knowledgeBaseName,
        UUID documentId,
        String documentTitle,
        String headingPath,
        String content,
        double score,
        List<KnowledgeMatchSource> matchSources) {
}
