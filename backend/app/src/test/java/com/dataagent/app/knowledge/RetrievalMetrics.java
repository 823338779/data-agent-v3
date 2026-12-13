package com.dataagent.app.knowledge;

import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

record RetrievalMetrics(double recall, double mrr, double ndcg) {

    static RetrievalMetrics atFive(List<String> ranking, Set<String> relevant) {
        int hits = 0;
        double reciprocalRank = 0;
        double dcg = 0;
        double ideal = 0;
        for (int rank = 1; rank <= 5; rank++) {
            double gain = Math.log(2) / Math.log(rank + 1);
            if (rank <= relevant.size()) {
                ideal += gain;
            }
            if (rank <= ranking.size() && relevant.contains(ranking.get(rank - 1))) {
                if (hits == 0) {
                    reciprocalRank = 1.0 / rank;
                }
                hits++;
                dcg += gain;
            }
        }
        return new RetrievalMetrics((double) hits / relevant.size(), reciprocalRank, dcg / ideal);
    }

    static RetrievalMetrics mean(List<RetrievalMetrics> queries) {
        return new RetrievalMetrics(
                queries.stream().mapToDouble(RetrievalMetrics::recall).average().orElseThrow(),
                queries.stream().mapToDouble(RetrievalMetrics::mrr).average().orElseThrow(),
                queries.stream().mapToDouble(RetrievalMetrics::ndcg).average().orElseThrow());
    }

    static int bestK(Map<Integer, RetrievalMetrics> validation, int currentK) {
        return validation.keySet().stream().max(Comparator
                .comparingDouble((Integer k) -> validation.get(k).recall())
                .thenComparingDouble(k -> validation.get(k).ndcg())
                .thenComparingInt(k -> -Math.abs(k - currentK))
                .thenComparingInt(k -> -k)).orElseThrow();
    }

    /** 按问题成对重采样，估计平均 Recall@5 差值的 95% 百分位区间。 */
    static double[] recallInterval(List<RetrievalMetrics> hybrid, List<RetrievalMetrics> baseline) {
        Random random = new Random(20261213);
        double[] means = new double[10_000];
        for (int i = 0; i < means.length; i++) {
            double sum = 0;
            for (int j = 0; j < hybrid.size(); j++) {
                int query = random.nextInt(hybrid.size());
                sum += hybrid.get(query).recall() - baseline.get(query).recall();
            }
            means[i] = sum / hybrid.size();
        }
        Arrays.sort(means);
        return new double[]{means[249], means[9749]};
    }
}
