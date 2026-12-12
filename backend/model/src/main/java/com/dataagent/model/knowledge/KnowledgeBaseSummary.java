package com.dataagent.model.knowledge;

import java.time.Instant;
import java.util.UUID;

/** 知识库列表与提示词目录使用的摘要信息。 */
public record KnowledgeBaseSummary(
        UUID id,
        String name,
        String description,
        long documentCount,
        Instant updatedAt) {
}
