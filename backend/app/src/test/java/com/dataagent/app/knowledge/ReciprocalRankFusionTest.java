package com.dataagent.app.knowledge;

import java.util.List;
import java.util.UUID;

import com.dataagent.model.knowledge.KnowledgeMatchSource;
import com.dataagent.model.knowledge.KnowledgeSearchHit;
import com.dataagent.model.knowledge.RankedKnowledgeHit;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ReciprocalRankFusionTest {

    private final UUID kbId = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
    private final UUID docId = UUID.fromString("cccccccc-cccc-cccc-cccc-cccccccccccc");

    @Test
    void prioritizesDualMatchedChunksAndPreservesSources() {
        RankedKnowledgeHit aBm25 = new RankedKnowledgeHit(docId + "#0", kbId, "指标库", docId, "GMV", "核心", "A", 15.0);
        RankedKnowledgeHit bBm25 = new RankedKnowledgeHit(docId + "#1", kbId, "指标库", docId, "UV", "核心", "B", 12.0);
        RankedKnowledgeHit cVec = new RankedKnowledgeHit(docId + "#2", kbId, "指标库", docId, "DAU", "核心", "C", 0.91);
        RankedKnowledgeHit aVec = new RankedKnowledgeHit(docId + "#0", kbId, "指标库", docId, "GMV", "核心", "A", 0.88);

        List<KnowledgeSearchHit> fused = ReciprocalRankFusion.fuse(
                List.of(aBm25, bBm25),
                List.of(cVec, aVec),
                3, 2,
                2);

        assertEquals(2, fused.size());
        assertEquals(docId + "#0", fused.get(0).chunkId());
        assertEquals(List.of(KnowledgeMatchSource.BM25, KnowledgeMatchSource.VECTOR), fused.get(0).matchSources());
        assertEquals(1.0 / 4 + 1.0 / 4, fused.get(0).score(), 1e-9);

        assertEquals(docId + "#2", fused.get(1).chunkId());
        assertEquals(1.0 / 3, fused.get(1).score(), 1e-9);
        assertEquals(List.of(KnowledgeMatchSource.VECTOR), fused.get(1).matchSources());
    }
}
