package com.dataagent.app.knowledge;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RetrievalExperimentTest {
    private static final Path DATA = Path.of("src/test/resources/retrieval");
    private static final Path OUTPUT = Path.of("target/retrieval");
    private static final int REFERENCE_K = 60;
    private static final int BM25_K = 3;
    private static final String TABLE = "| 方案 | 题数 | Recall@5 | MRR@5 | nDCG@5 |\n|---|---:|---:|---:|---:|";

    private final List<String> report = new ArrayList<>();
    private final List<String> details = new ArrayList<>();
    private Map<String, RetrievalRanking> rankings;

    @Test
    void compareOnHeldOutQuestions() throws IOException {
        Files.createDirectories(OUTPUT);
        String corpus = Files.readString(DATA.resolve("corpus.md"));
        List<String[]> rows = Files.readAllLines(DATA.resolve("queries.tsv")).stream()
                .skip(1).map(line -> line.split("\t")).toList();
        rankings = loadRankings(corpus, rows);
        details.add("split\ttype\tquery\trelevant\tmethod\ttop5\trecall\tmrr\tndcg");
        report.add("# RRF 召回实验\n\n## 调参集\n");
        report.add(TABLE);
        List<String[]> dev = rows.stream().filter(row -> row[0].equals("dev")).toList();
        Map<Integer, RetrievalMetrics> validation = new LinkedHashMap<>();
        for (int k : List.of(1, 3, 5, 10, 20, 40, REFERENCE_K, 80, 100)) {
            List<RetrievalMetrics> scores = measure(dev, "RRF k=" + k, ranking -> ranking.fuse(k));
            validation.put(k, RetrievalMetrics.mean(scores));
        }
        int selectedK = RetrievalMetrics.bestK(validation, REFERENCE_K);

        report.add("\n## 向量降权调参集（固定 BM25 k=" + BM25_K + "）\n");
        report.add(TABLE);
        Map<Integer, RetrievalMetrics> dualK = new LinkedHashMap<>();
        Map<Integer, RetrievalMetrics> weighted = new LinkedHashMap<>();
        for (int vectorK : List.of(BM25_K, 4, 7, 9, 15, 19, 39, 79)) {
            // 向量第 1 名满足 weight / (BM25_K + 1) = 1 / (vectorK + 1)。
            double weight = firstRankWeight(vectorK);
            dualK.put(vectorK, RetrievalMetrics.mean(measure(dev, "双 k，向量 k=" + vectorK,
                    ranking -> ranking.adjustVector(BM25_K, vectorK, 1.0))));
            weighted.put(vectorK, RetrievalMetrics.mean(measure(dev, "加权，向量权重=" + weight,
                    ranking -> ranking.adjustVector(BM25_K, BM25_K, weight))));
        }
        int vectorK = RetrievalMetrics.bestK(dualK, BM25_K);
        double weight = firstRankWeight(RetrievalMetrics.bestK(weighted, BM25_K));
        compareTestSet(rows.stream().filter(row -> row[0].equals("test")).toList(), selectedK, vectorK, weight);
        Files.write(OUTPUT.resolve("summary.md"), report);
        Files.write(OUTPUT.resolve("details.tsv"), details);
        System.out.println(String.join("\n", report));
    }

    private static double firstRankWeight(int vectorK) {
        return (BM25_K + 1.0) / (vectorK + 1.0);
    }

    private Map<String, RetrievalRanking> loadRankings(String corpus, List<String[]> rows) throws IOException {
        List<String> queries = rows.stream().map(row -> row[2]).toList();
        assertEquals(queries.size(), new HashSet<>(queries).size(), "问题重复");
        Set<String> headings = corpus.lines().filter(line -> line.startsWith("## "))
                .map(line -> line.substring(3)).collect(Collectors.toSet());
        Set<String> used = new HashSet<>();
        for (String[] row : rows) {
            assertTrue(Set.of("dev", "test").contains(row[0]), row[0]);
            for (String answer : row[3].split(",")) {
                assertTrue(headings.contains(answer), "不存在的答案分块 " + answer);
                assertTrue(used.add(answer), "重复使用的答案分块 " + answer);
            }
        }

        JsonMapper json = JsonMapper.builder().build();
        Path snapshot = DATA.resolve("rankings.json");
        if (Boolean.getBoolean("retrieval.live")) {
            snapshot = OUTPUT.resolve("rankings.json");
            json.writerWithDefaultPrettyPrinter().writeValue(snapshot.toFile(), RetrievalCapture.collect(corpus, queries));
        }
        Map<String, RetrievalRanking> captured = json.readValue(snapshot.toFile(),
                json.getTypeFactory().constructMapType(Map.class, String.class, RetrievalRanking.class));
        assertEquals(Set.copyOf(queries), captured.keySet());
        for (RetrievalRanking ranking : captured.values()) {
            assertEquals(ranking.fuse(BM25_K), ranking.adjustVector(BM25_K, BM25_K, 1.0));
            for (List<String> channel : List.of(ranking.bm25(), ranking.vector())) {
                assertTrue(headings.containsAll(channel));
                assertEquals(channel.size(), new HashSet<>(channel).size());
            }
        }

        return captured;
    }

    private void compareTestSet(List<String[]> test, int selectedK, int vectorK, double weight) {
        report.add("\n先比较 Recall@5，再比较 nDCG@5。仍同分时共享 k 取接近 " + REFERENCE_K
                + " 的值，降权实验取降幅较小的值。\n\n选中共享 k=" + selectedK + "、双 k=("
                + BM25_K + ", " + vectorK + ")、共享 k=" + BM25_K + " 时向量权重=" + weight + "。"
                + "\n\n## 测试集回放\n\n降权实验复用第一轮测试题，结果用于探索。\n");
        report.add(TABLE);
        List<RetrievalMetrics> bm25 = measure(test, "BM25", RetrievalRanking::bm25);
        List<RetrievalMetrics> vector = measure(test, "向量", RetrievalRanking::vector);
        List<RetrievalMetrics> current = measure(test, "RRF k=" + REFERENCE_K, ranking -> ranking.fuse(REFERENCE_K));
        List<RetrievalMetrics> selected = selectedK == REFERENCE_K ? current
                : measure(test, "RRF k=" + selectedK, ranking -> ranking.fuse(selectedK));
        String dualName = "双 k，向量 k=" + vectorK;
        String weightName = "加权，向量权重=" + weight;
        List<RetrievalMetrics> dual = measure(test, dualName, ranking -> ranking.adjustVector(BM25_K, vectorK, 1.0));
        List<RetrievalMetrics> weighted = measure(test, weightName,
                ranking -> ranking.adjustVector(BM25_K, BM25_K, weight));
        report.add("\n## 测试集 Recall@5 差值\n");
        report.add("| RRF 参数 | 对照 | 胜 / 平 / 负 | 差值 | 配对 bootstrap 95% 区间 |\n|---|---|---:|---:|---:|");
        String referenceName = "k=" + REFERENCE_K;
        String selectedName = "k=" + selectedK;
        compare(referenceName, current, "BM25", bm25);
        compare(referenceName, current, "向量", vector);
        if (selectedK != REFERENCE_K) {
            compare(selectedName, selected, "BM25", bm25);
            compare(selectedName, selected, "向量", vector);
            compare(selectedName, selected, referenceName, current);
        }
        compare(dualName, dual, "BM25", bm25);
        compare(dualName, dual, "向量", vector);
        compare(dualName, dual, selectedName, selected);
        compare(weightName, weighted, "BM25", bm25);
        compare(weightName, weighted, "向量", vector);
        compare(weightName, weighted, selectedName, selected);
    }

    private List<RetrievalMetrics> measure(List<String[]> rows, String method,
            Function<RetrievalRanking, List<String>> rank) {
        List<RetrievalMetrics> scores = new ArrayList<>();
        for (String[] row : rows) {
            List<String> top = rank.apply(rankings.get(row[2])).stream().limit(5).toList();
            RetrievalMetrics score = RetrievalMetrics.atFive(top, Set.of(row[3].split(",")));
            scores.add(score);
            details.add(String.join("\t", row) + "\t" + method + "\t" + String.join(",", top)
                    + "\t" + score.recall() + "\t" + score.mrr() + "\t" + score.ndcg());
        }
        RetrievalMetrics mean = RetrievalMetrics.mean(scores);
        report.add(String.format(Locale.ROOT, "| %s | %d | %.4f | %.4f | %.4f |",
                method, rows.size(), mean.recall(), mean.mrr(), mean.ndcg()));
        return scores;
    }

    private void compare(String method, List<RetrievalMetrics> selected, String name, List<RetrievalMetrics> baseline) {
        int wins = 0;
        int losses = 0;
        for (int i = 0; i < selected.size(); i++) {
            double delta = selected.get(i).recall() - baseline.get(i).recall();
            if (delta > 0) wins++;
            if (delta < 0) losses++;
        }
        double gain = RetrievalMetrics.mean(selected).recall() - RetrievalMetrics.mean(baseline).recall();
        double[] interval = RetrievalMetrics.recallInterval(selected, baseline);
        report.add(String.format(Locale.ROOT, "| %s | %s | %d / %d / %d | %+.4f | [%+.4f, %+.4f] |",
                method, name, wins, selected.size() - wins - losses, losses, gain, interval[0], interval[1]));
    }
}
