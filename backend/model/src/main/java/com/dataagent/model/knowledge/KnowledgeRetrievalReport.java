package com.dataagent.model.knowledge;

import java.util.List;

/** 候选按融合顺序排列，前 returnedCount 条是本次检索测试选中的分块。 */
public record KnowledgeRetrievalReport(
        int topK,
        int bm25TopK,
        double bm25MinScore,
        int vectorTopK,
        float vectorMinSimilarity,
        int bm25RrfK,
        int vectorRrfK,
        int returnedCount,
        List<KnowledgeRetrievalCandidate> candidates) {
}
