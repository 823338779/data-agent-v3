package com.dataagent.app.knowledge;

import java.util.ArrayList;
import java.util.List;

import com.dataagent.model.knowledge.KnowledgeMatchSource;
import com.dataagent.model.knowledge.KnowledgeSearchHit;
import com.dataagent.model.knowledge.RankedKnowledgeHit;

/** 聚合单条分块在多路检索中的 RRF 得分与召回来源。 */
final class RrfCandidate {
    private final RankedKnowledgeHit hit;
    private final List<KnowledgeMatchSource> sources = new ArrayList<>(2);
    private double score;

    RrfCandidate(RankedKnowledgeHit hit) {
        this.hit = hit;
    }

    void addRank(KnowledgeMatchSource source, int rank, int rrfK) {
        if (!sources.contains(source)) {
            sources.add(source);
        }
        score += 1.0 / (rrfK + rank);
    }

    double score() {
        return score;
    }

    KnowledgeSearchHit toHit() {
        return new KnowledgeSearchHit(
                hit.chunkId(),
                hit.knowledgeBaseId(),
                hit.knowledgeBaseName(),
                hit.documentId(),
                hit.documentTitle(),
                hit.headingPath(),
                hit.content(),
                score,
                List.copyOf(sources));
    }
}
