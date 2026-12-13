package com.dataagent.app.knowledge;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.dataagent.model.knowledge.KnowledgeRetrievalCandidate;
import com.dataagent.model.knowledge.KnowledgeSearchHit;
import com.dataagent.model.knowledge.RankedKnowledgeHit;

/** 按分块合并测试分数，只有业务召回命中的分块才有单路排名。 */
final class KnowledgeRetrievalTrace {
    private final Map<String, RankedKnowledgeHit> chunks = new LinkedHashMap<>();
    private final Map<String, Double> bm25Scores = new LinkedHashMap<>();
    private final Map<String, Double> vectorScores = new LinkedHashMap<>();
    private final Map<String, Integer> bm25Ranks = new LinkedHashMap<>();
    private final Map<String, Integer> vectorRanks = new LinkedHashMap<>();

    KnowledgeRetrievalTrace(List<RankedKnowledgeHit> bm25Hits, List<RankedKnowledgeHit> vectorHits) {
        for (RankedKnowledgeHit hit : bm25Hits) {
            bm25Ranks.put(hit.chunkId(), bm25Ranks.size() + 1);
            recordBm25(hit);
        }
        for (RankedKnowledgeHit hit : vectorHits) {
            vectorRanks.put(hit.chunkId(), vectorRanks.size() + 1);
            recordVector(hit);
        }
    }

    void recordBm25(RankedKnowledgeHit hit) {
        chunks.putIfAbsent(hit.chunkId(), hit);
        bm25Scores.putIfAbsent(hit.chunkId(), hit.rawScore());
    }

    void recordVector(RankedKnowledgeHit hit) {
        chunks.putIfAbsent(hit.chunkId(), hit);
        vectorScores.putIfAbsent(hit.chunkId(), hit.rawScore());
    }

    List<UUID> documentIds() {
        return chunks.values().stream().map(RankedKnowledgeHit::documentId).distinct().toList();
    }

    List<KnowledgeRetrievalCandidate> candidates(List<KnowledgeSearchHit> fused, Set<UUID> activeDocIds) {
        Map<String, Double> scores = new LinkedHashMap<>();
        fused.forEach(hit -> scores.put(hit.chunkId(), hit.score()));
        chunks.keySet().forEach(id -> scores.putIfAbsent(id, null));
        List<KnowledgeRetrievalCandidate> results = new ArrayList<>();
        scores.forEach((id, rrfScore) -> {
            RankedKnowledgeHit hit = chunks.get(id);
            if (!activeDocIds.contains(hit.documentId())) return;
            Double vectorScore = vectorScores.get(id);
            results.add(new KnowledgeRetrievalCandidate(id, hit.knowledgeBaseName(), hit.documentTitle(),
                    hit.headingPath(), hit.content(), bm25Scores.get(id), bm25Ranks.get(id), vectorScore,
                    vectorScore == null ? null : 2 * vectorScore - 1, vectorRanks.get(id), rrfScore));
        });
        return results;
    }
}
