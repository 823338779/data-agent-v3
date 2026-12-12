package com.dataagent.model.knowledge;

import java.util.List;

/** search_knowledge 工具出参。 */
public record SearchKnowledgeResponse(
        String status,
        String message,
        List<KnowledgeSearchHit> hits) {
}
