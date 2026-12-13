package com.dataagent.app.knowledge;

import java.util.List;
import java.util.Map;
import java.util.Set;

import com.dataagent.model.knowledge.KnowledgeRetrievalCandidate;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

class RetrievalMetricsTest {

    @Test
    void scoresAllRelevantChunksButOnlyWithinTheFirstFiveResults() {
        RetrievalMetrics metrics = RetrievalMetrics.atFive(
                List.of("a", "b", "c", "d", "e", "f"), Set.of("b", "d", "f"));

        assertEquals(2.0 / 3, metrics.recall(), 1e-9);
        assertEquals(0.5, metrics.mrr(), 1e-9);
        assertEquals((0.630929754 + 0.430676558) / (1 + 0.630929754 + 0.5), metrics.ndcg(), 1e-9);
    }

    @Test
    void averagesByQueryIncludingEmptyRankings() {
        RetrievalMetrics first = RetrievalMetrics.atFive(List.of("a"), Set.of("a"));
        RetrievalMetrics missed = RetrievalMetrics.atFive(List.of(), Set.of("b", "c"));

        assertEquals(new RetrievalMetrics(0.5, 0.5, 0.5), RetrievalMetrics.mean(List.of(first, missed)));
    }

    @Test
    void pairedIntervalPreservesTheWithinQueryGain() {
        List<RetrievalMetrics> baseline = List.of(new RetrievalMetrics(0, 0, 0), new RetrievalMetrics(0.5, 0.5, 0.5));
        List<RetrievalMetrics> hybrid = List.of(new RetrievalMetrics(0.5, 0.5, 0.5), new RetrievalMetrics(1, 1, 1));

        assertArrayEquals(new double[]{0.5, 0.5}, RetrievalMetrics.recallInterval(hybrid, baseline));
    }

    @Test
    void tunesForRecallThenNdcgAndKeepsCurrentKOnTies() {
        RetrievalMetrics best = new RetrievalMetrics(0.8, 0.5, 0.7);
        assertEquals(5, RetrievalMetrics.bestK(Map.of(
                1, new RetrievalMetrics(0.7, 1, 0.9),
                5, best,
                60, new RetrievalMetrics(0.8, 0.9, 0.6)), 60));
        assertEquals(60, RetrievalMetrics.bestK(Map.of(1, best, 60, best), 60));
    }

    @Test
    void replaysOnlyQualifiedRanksInTheOriginalOrderOfEachChannel() {
        RetrievalRanking ranking = RetrievalRanking.from(List.of(
                candidate("两路", 2, 1), candidate("关键词", 1, null),
                candidate("语义", null, 2), candidate("阈值下", null, null)));

        assertEquals(List.of("关键词", "两路"), ranking.bm25());
        assertEquals(List.of("两路", "语义"), ranking.vector());
        assertEquals(List.of("两路", "关键词", "语义"), ranking.fuse(60));
    }

    @Test
    void reranksBeforeTruncationAndCanFavorASingleFirstPlaceAtSmallK() {
        RetrievalRanking ranking = new RetrievalRanking(
                List.of("a", "b", "c", "d", "e", "shared"),
                List.of("v", "w", "x", "y", "z", "shared"));

        assertEquals(List.of("a", "v", "b", "w", "shared"), ranking.fuse(1));
        assertEquals(List.of("shared", "a", "v", "b", "w"), ranking.fuse(60));
    }

    @Test
    void largerVectorKRetainsMoreOfTheLowerRanksThanAConstantWeight() {
        RetrievalRanking ranking = new RetrievalRanking(List.of("a", "b", "c", "d"), List.of("v", "w", "x", "c"));

        // 向量第一名都加 1/8。第四名分别加 1/11 和 1/14，决定 c 能否超过 a。
        assertEquals(List.of("c", "a", "b", "d", "v"), ranking.adjustVector(3, 7, 1.0));
        assertEquals(List.of("a", "c", "b", "d", "v"), ranking.adjustVector(3, 3, 0.5));
        assertEquals(ranking.fuse(3), ranking.adjustVector(3, 3, 1.0));
    }

    private KnowledgeRetrievalCandidate candidate(String title, Integer bm25Rank, Integer vectorRank) {
        return new KnowledgeRetrievalCandidate(title, "库", "文档", title, "内容", 0.3, bm25Rank,
                0.6, 0.2, vectorRank, null);
    }
}
