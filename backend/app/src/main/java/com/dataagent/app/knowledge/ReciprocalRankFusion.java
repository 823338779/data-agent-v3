package com.dataagent.app.knowledge;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.dataagent.model.knowledge.KnowledgeMatchSource;
import com.dataagent.model.knowledge.KnowledgeSearchHit;
import com.dataagent.model.knowledge.RankedKnowledgeHit;

/** 倒数排名融合（RRF）：不依赖各路原始分数量纲，按排名合并 BM25 与向量召回。 */
public final class ReciprocalRankFusion {

    private ReciprocalRankFusion() {
    }

    public static List<KnowledgeSearchHit> fuse(List<RankedKnowledgeHit> bm25Hits,
            List<RankedKnowledgeHit> vectorHits, int bm25RrfK, int vectorRrfK, int limit) {
        Map<String, RrfCandidate> merged = new LinkedHashMap<>();
        accumulate(merged, bm25Hits, KnowledgeMatchSource.BM25, bm25RrfK);
        accumulate(merged, vectorHits, KnowledgeMatchSource.VECTOR, vectorRrfK);
        return merged.values().stream()
                .map(RrfCandidate::toHit)
                .sorted(Comparator.comparingDouble(KnowledgeSearchHit::score).reversed())
                .limit(Math.max(0, limit))
                .toList();
    }

    private static void accumulate(Map<String, RrfCandidate> merged, List<RankedKnowledgeHit> hits,
            KnowledgeMatchSource source, int rrfK) {
        if (hits == null) {
            return;
        }
        for (int i = 0; i < hits.size(); i++) {
            RankedKnowledgeHit hit = hits.get(i);
            RrfCandidate candidate = merged.computeIfAbsent(hit.chunkId(), ignored -> new RrfCandidate(hit));
            candidate.addRank(source, i + 1, rrfK);
        }
    }
}
