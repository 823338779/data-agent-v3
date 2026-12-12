package com.dataagent.model.knowledge;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

/** search_knowledge 工具出参。 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record SearchKnowledgeResponse(
        String query,
        Integer hitCount,
        List<KnowledgeSearchHit> hits,
        String error) {
}
