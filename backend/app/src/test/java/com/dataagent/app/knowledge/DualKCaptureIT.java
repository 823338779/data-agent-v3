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

/** 显式采集实验数据。每次新实验独占一个索引，结束后保留索引与原始预览结果。 */
final class DualKCaptureIT {
    private static final Path ROOT = Path.of("../../experiments/rrf-dual-k");
    private static final UUID USER = new UUID(1, 1);
    private static final UUID KB = new UUID(2, 2);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final String runId = System.getProperty("dual.run");
    private final Path run = ROOT.resolve("runs").resolve(runId);
    private final String indexName = "agent_rrf_dualk_" + runId;

    @Test
    void captureDev() throws IOException {
        capture("dev");
    }

    @Test
    void captureTest() throws IOException {
        assertTrue(Files.exists(run.resolve("selection.json")));
        capture("test");
    }

    private ConfigurableApplicationContext openContext() {
        assertTrue(Files.exists(run.resolve("inputs.json")));
        return new SpringApplicationBuilder(RagConfiguration.class)
                .web(WebApplicationType.NONE)
                .properties("spring.config.additional-location=optional:file:../../.env[.properties]").run();
    }

    static List<KnowledgeChunk> chunks(RagProperties properties) throws IOException {
        MarkdownDocumentChunker chunker = new MarkdownDocumentChunker(properties);
        String markdown = Files.readString(ROOT.resolve("data/documents.md")).replace("\r\n", "\n");
        String[] docs = markdown.substring(2).split("\n# ");
        List<KnowledgeChunk> all = new ArrayList<>();
        for (int i = 0; i < docs.length; i++) {
            String[] parts = docs[i].split("\n", 2);
            List<KnowledgeChunk> sections = chunker.chunk(USER, KB, "双 k 实验", new UUID(0, i + 1),
                    parts[0], parts[1].trim());
            if (i < 36) {
                assertEquals(4, sections.size());
            } else {
                assertTrue(sections.size() > 1);
            }
            all.addAll(sections);
        }
        List<KnowledgeChunk> old = chunker.chunk(USER, KB, "双 k 实验", new UUID(0, docs.length + 1),
                "青岚商城数据字典", Files.readString(Path.of("src/test/resources/retrieval/corpus.md")));
        assertEquals(132, old.size());
        all.addAll(old);
        return all;
    }

    private void capture(String split) throws IOException {
        try (ConfigurableApplicationContext context = openContext()) {
            RagProperties properties = context.getBean(RagProperties.class);
            ElasticsearchClient client = context.getBean(ElasticsearchClient.class);
            properties.getElasticsearch().setIndexName(indexName);
            properties.getRetrieval().setVectorMinSimilarity(0.55f);
            ElasticsearchKnowledgeIndex index = new ElasticsearchKnowledgeIndex(client, properties, false);
            EmbeddingClient embedding = new OpenRouterEmbeddingClient(properties);
            List<KnowledgeChunk> chunks = chunks(properties);
            UUID[] docs = chunks.stream().map(KnowledgeChunk::documentId).distinct().toArray(UUID[]::new);
            Path settings = run.resolve("settings.json");
            if (split.equals("dev") && !Files.exists(settings)) {
                assertFalse(client.indices().exists(e -> e.index(indexName)).value());
                Files.writeString(run.resolve("chunks.json"), JSON.writeValueAsString(chunks));
                List<float[]> vectors = embed("E", chunks.stream().map(MarkdownDocumentChunker::embeddingInput).toList(),
                        properties, embedding);
                int start = 0;
                for (UUID doc : docs) {
                    List<KnowledgeChunk> batch = chunks.stream().filter(c -> doc.equals(c.documentId())).toList();
                    index.replaceDocumentChunks(USER, doc, batch, vectors.subList(start, start + batch.size()));
                    start += batch.size();
                }
                Files.writeString(settings, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(Map.of(
                        "index", indexName, "es", client.info().version().number(), "documents", docs.length,
                        "chunks", chunks.size(), "chunk", properties.getChunk(), "retrieval", properties.getRetrieval(),
                        "analyzer", properties.getElasticsearch().getAnalyzer(), "model", properties.getEmbedding().getModel(),
                        "dimensions", properties.getEmbedding().getDimensions(), "batch", properties.getEmbedding().getBatchSize())));
            }
            assertEquals(chunks.size(), client.count(r -> r.index(indexName)).count());
            assertEquals(Files.readString(run.resolve("chunks.json")), JSON.writeValueAsString(chunks));
            InMemoryKnowledgeDocumentService documents = RetrievalCapture.indexedDocuments(chunks);
            List<String> rows = Files.readAllLines(ROOT.resolve("data/" + split + ".tsv"));
            Path output = run.resolve(split + ".jsonl");
            int done = Files.exists(output) ? Files.readAllLines(output).size() : 0;
            for (int i = done + 1; i < rows.size(); i++) {
                String[] row = rows.get(i).split("\t");
                float[] queryVector = embedding.embed(List.of(row[3])).get(0);
                HybridKnowledgeRetriever retriever = new HybridKnowledgeRetriever(
                        new StubKnowledgeBasePersistenceService(List.of(KB)),
                        documents, index,
                        inputs -> List.of(queryVector), properties);
                KnowledgeRetrievalReport report = retriever.preview(USER, row[3], KB, 5);
                Files.writeString(output, JSON.writeValueAsString(Map.of(
                        "id", row[0], "vector", queryVector, "report", report)) + "\n",
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                System.out.printf("%s %d/%d %s%n", split, i, rows.size() - 1, row[0]);
            }
        }
    }

    /** 按切片顺序保存大端 float32，保留已成功向量化的批次。 */
    private List<float[]> embed(String variant, List<String> texts, RagProperties properties, EmbeddingClient client)
            throws IOException {
        Path file = run.resolve(variant + ".f32");
        int dim = properties.getEmbedding().getDimensions();
        int size = properties.getEmbedding().getBatchSize();
        int done = Files.exists(file) ? Math.toIntExact(Files.size(file) / (Float.BYTES * dim)) : 0;
        try (DataOutputStream out = new DataOutputStream(Files.newOutputStream(file,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND))) {
            for (int i = done; i < texts.size(); i += size) {
                int end = Math.min(texts.size(), i + size);
                for (float[] vector : client.embed(texts.subList(i, end))) {
                    for (float x : vector) {
                        out.writeFloat(x);
                    }
                }
                System.out.printf("embedding %s %d/%d%n", variant, end, texts.size());
            }
        }
        FloatBuffer buffer = ByteBuffer.wrap(Files.readAllBytes(file)).asFloatBuffer();
        List<float[]> vectors = new ArrayList<>();
        while (buffer.hasRemaining()) {
            float[] vector = new float[dim];
            buffer.get(vector);
            vectors.add(vector);
        }
        assertEquals(texts.size(), vectors.size());
        return vectors;
    }

    @Test
    void variants() throws IOException {
        try (ConfigurableApplicationContext context = openContext()) {
            RagProperties properties = context.getBean(RagProperties.class);
            EmbeddingClient client = new OpenRouterEmbeddingClient(properties);
            List<KnowledgeChunk> chunks = chunks(properties);
            for (String variant : List.of("A", "B", "C", "D")) {
                List<String> texts = new ArrayList<>();
                for (KnowledgeChunk chunk : chunks) {
                    String body = chunk.content().replaceFirst("^#{1,6} [^\n]*\n+", "");
                    String pathAndBody = chunk.headingPath() + "\n" + body;
                    texts.add(switch (variant) {
                        case "A" -> chunk.content();
                        case "B" -> body;
                        case "C" -> pathAndBody;
                        default -> chunk.documentTitle() + "\n" + pathAndBody;
                    });
                }
                embed(variant, texts, properties, client);
            }
        }
    }
}
