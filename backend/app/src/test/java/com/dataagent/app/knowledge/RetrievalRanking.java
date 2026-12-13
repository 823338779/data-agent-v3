package com.dataagent.app.knowledge;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import com.dataagent.model.knowledge.KnowledgeRetrievalCandidate;
import com.dataagent.model.knowledge.KnowledgeSearchHit;
import com.dataagent.model.knowledge.RankedKnowledgeHit;

/** 实验语料的每个标题对应一个分块，使用标题作为可读、稳定的分块标识。 */
record RetrievalRanking(List<String> bm25, List<String> vector) {

    static RetrievalRanking from(List<KnowledgeRetrievalCandidate> candidates) {
        return new RetrievalRanking(ranked(candidates, KnowledgeRetrievalCandidate::bm25Rank),
                ranked(candidates, KnowledgeRetrievalCandidate::vectorRank));
    }

    private static List<String> ranked(List<KnowledgeRetrievalCandidate> candidates,
            Function<KnowledgeRetrievalCandidate, Integer> rank) {
        return candidates.stream().filter(hit -> rank.apply(hit) != null)
                .sorted(Comparator.comparing(rank)).map(KnowledgeRetrievalCandidate::headingPath).toList();
    }

    List<String> fuse(int k) {
        return ReciprocalRankFusion.fuse(hits(bm25), hits(vector), k, k, 5).stream()
                .map(KnowledgeSearchHit::chunkId).toList();
    }

    /** 实验用双 k 和加权 RRF，平分时沿用项目中先 BM25 后向量的顺序。 */
    List<String> adjustVector(int bm25K, int vectorK, double vectorWeight) {
        Map<String, Double> scores = new LinkedHashMap<>();
        for (int i = 0; i < bm25.size(); i++) {
            scores.put(bm25.get(i), 1.0 / (bm25K + i + 1));
        }
        for (int i = 0; i < vector.size(); i++) {
            scores.merge(vector.get(i), vectorWeight / (vectorK + i + 1), Double::sum);
        }
        return scores.entrySet().stream().sorted(Map.Entry.<String, Double>comparingByValue().reversed())
                .limit(5).map(Map.Entry::getKey).toList();
    }

    private static List<RankedKnowledgeHit> hits(List<String> headings) {
        return headings.stream().map(id -> new RankedKnowledgeHit(id, null, "", null, "", id, "", 0)).toList();
    }
}
