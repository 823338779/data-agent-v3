package com.dataagent.app.knowledge;

import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import com.dataagent.app.config.RagConfiguration;
import com.dataagent.app.config.RagProperties;
import com.dataagent.model.knowledge.KnowledgeChunk;
import com.dataagent.model.knowledge.KnowledgeRetrievalReport;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 新题上的独立输入对照。仅在测试实例里放开相似度门槛，保留两个新索引。 */
final class InputComparisonIT {
    private static final Path ROOT = Path.of("../../experiments/rrf-dual-k");
    private static final Path BASE = ROOT.resolve("runs/20261213-01");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final String runId = System.getProperty("dual.run");
    private final Path run = ROOT.resolve("runs").resolve(runId);

    @Test
    void compareDev() throws IOException {
        collect("dev");
    }

    @Test
    void compareTest() throws IOException {
        assertTrue(Files.exists(run.resolve("selection.json")));
        collect("test");
    }

    private void collect(String split) throws IOException {
        assertTrue(Files.exists(run.resolve("inputs.json")));
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(RagConfiguration.class)
                .web(WebApplicationType.NONE)
                .properties("spring.config.additional-location=optional:file:../../.env[.properties]").run()) {
            RagProperties properties = context.getBean(RagProperties.class);
            ElasticsearchClient client = context.getBean(ElasticsearchClient.class);
            EmbeddingClient embedding = new OpenRouterEmbeddingClient(properties);
            List<KnowledgeChunk> chunks = DualKCaptureIT.chunks(properties);
            List<KnowledgeChunk> saved = List.of(JSON.readValue(BASE.resolve("chunks.json").toFile(),
                    KnowledgeChunk[].class));
            assertEquals(saved.stream().map(MarkdownDocumentChunker::embeddingInput).toList(),
                    chunks.stream().map(MarkdownDocumentChunker::embeddingInput).toList());
            int original = chunks.size();
            UUID user = chunks.get(0).userId();
            UUID kb = chunks.get(0).knowledgeBaseId();
            MarkdownDocumentChunker chunker = new MarkdownDocumentChunker(properties);
            String markdown = Files.readString(ROOT.resolve("data/followup.md")).replace("\r\n", "\n");
            String[] articles = markdown.substring(2).split("\n# ");
            for (int i = 0; i < articles.length; i++) {
                String[] fields = articles[i].split("\n", 2);
                List<KnowledgeChunk> extra = chunker.chunk(user, kb, "双 k 实验", new UUID(0, 40 + i),
                        fields[0], fields[1].trim());
                assertEquals(4, extra.size());
                chunks.addAll(extra);
            }
            UUID[] docs = chunks.stream().map(KnowledgeChunk::documentId).distinct().toArray(UUID[]::new);
            InMemoryKnowledgeDocumentService documents = RetrievalCapture.indexedDocuments(chunks);
            String questionFile = split.equals("dev") ? "dev.tsv" : "holdout.tsv";
            List<String[]> rows = Files.readAllLines(ROOT.resolve("data/" + questionFile)).stream()
                    .skip(1).map(line -> line.split("\t")).toList();
            properties.getRetrieval().setVectorMinSimilarity(-1f);
            for (String variant : List.of("plain", "prefix")) {
                boolean prefix = variant.equals("prefix");
                Path dir = Files.createDirectories(run.resolve(variant));
                String name = "agent_rrf_dualk_" + runId + "_" + variant;
                properties.getElasticsearch().setIndexName(name);
                ElasticsearchKnowledgeIndex index = new ElasticsearchKnowledgeIndex(client, properties, prefix);
                Path metadata = dir.resolve("settings.json");
                if (split.equals("dev") && !Files.exists(metadata)) {
                    assertFalse(client.indices().exists(e -> e.index(name)).value());
                    Files.writeString(dir.resolve("chunks.json"), JSON.writeValueAsString(chunks));
                    Path target = dir.resolve("E.f32");
                    Files.copy(BASE.resolve(prefix ? "passage.f32" : "E.f32"), target,
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    List<String> inputs = chunks.subList(original, chunks.size()).stream()
                            .map(c -> (prefix ? "passage: " : "") + MarkdownDocumentChunker.embeddingInput(c)).toList();
                    try (DataOutputStream out = new DataOutputStream(Files.newOutputStream(target,
                            StandardOpenOption.APPEND))) {
                        for (float[] vector : embedding.embed(inputs)) {
                            for (float x : vector) {
                                out.writeFloat(x);
                            }
                        }
                    }
                    int dimensions = properties.getEmbedding().getDimensions();
                    FloatBuffer floats = ByteBuffer.wrap(Files.readAllBytes(target)).asFloatBuffer();
                    for (UUID doc : docs) {
                        List<KnowledgeChunk> group = chunks.stream().filter(c -> doc.equals(c.documentId())).toList();
                        List<float[]> vectors = new ArrayList<>();
                        for (KnowledgeChunk chunk : group) {
                            float[] vector = new float[dimensions];
                            floats.get(vector);
                            vectors.add(vector);
                        }
                        index.replaceDocumentChunks(user, doc, group, vectors);
                    }
                    assertFalse(floats.hasRemaining());
                    Files.writeString(metadata, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(Map.of(
                            "index", name, "es", client.info().version().number(), "documents", docs.length,
                            "chunks", chunks.size(), "prefix", prefix, "retrieval", properties.getRetrieval(),
                            "analyzer", properties.getElasticsearch().getAnalyzer(),
                            "model", properties.getEmbedding().getModel(), "dimensions", dimensions)));
                }
                assertEquals(chunks.size(), client.count(r -> r.index(name)).count());
                assertEquals(Files.readString(dir.resolve("chunks.json")), JSON.writeValueAsString(chunks));
                Path output = dir.resolve(split + ".jsonl");
                if (Files.exists(output)) {
                    continue;
                }
                List<float[]> vectors = embedding.embed(rows.stream()
                        .map(r -> (prefix ? "query: " : "") + r[3]).toList());
                StringBuilder data = new StringBuilder();
                for (int i = 0; i < rows.size(); i++) {
                    String[] row = rows.get(i);
                    float[] queryVector = vectors.get(i);
                    HybridKnowledgeRetriever retriever = new HybridKnowledgeRetriever(
                            new StubKnowledgeBasePersistenceService(List.of(kb)),
                            documents, index,
                            inputs -> List.of(queryVector), properties);
                    KnowledgeRetrievalReport report = retriever.preview(user, row[3], kb, 5);
                    data.append(JSON.writeValueAsString(Map.of(
                            "id", row[0], "vector", queryVector, "report", report))).append('\n');
                    System.out.printf("%s %s %d/%d %s%n", variant, split, i + 1, rows.size(), row[0]);
                }
                Files.writeString(output, data);
            }
        }
    }
}
