package com.dataagent.model.knowledge;

/** 单路分数为空表示该路未命中，有分数但无排名表示未通过该路阈值。 */
public record KnowledgeRetrievalCandidate(
        String chunkId,
        String knowledgeBaseName,
        String documentTitle,
        String headingPath,
        String content,
        Double bm25Score,
        Integer bm25Rank,
        Double vectorScore,
        Double cosineSimilarity,
        Integer vectorRank,
        Double rrfScore) {
}
