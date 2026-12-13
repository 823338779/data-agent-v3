package com.dataagent.app.knowledge;

import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import com.dataagent.app.config.RagConfiguration;
import com.dataagent.app.config.RagProperties;
import com.dataagent.model.knowledge.KnowledgeChunk;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.json.JsonMapper;

/** 调参集的补充诊断，文本前缀与批量请求对照，不访问测试题及索引。 */
final class EmbeddingPrefixIT {
    private static final Path ROOT = Path.of("../../experiments/rrf-dual-k");

    @Test
    void prefixes() throws IOException {
        Path run = ROOT.resolve("runs").resolve(System.getProperty("dual.run"));
        KnowledgeChunk[] chunks = JsonMapper.builder().build()
                .readValue(run.resolve("chunks.json").toFile(), KnowledgeChunk[].class);
        List<String> questions = Files.readAllLines(ROOT.resolve("data/dev.tsv")).stream()
                .skip(1).map(row -> row.split("\t")[3]).toList();
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(RagConfiguration.class)
                .web(WebApplicationType.NONE)
                .properties("spring.config.additional-location=optional:file:../../.env[.properties]").run()) {
            EmbeddingClient client = new OpenRouterEmbeddingClient(context.getBean(RagProperties.class));
            save(run.resolve("batch.f32"), client, questions);
            save(run.resolve("query.f32"), client, questions.stream().map(q -> "query: " + q).toList());
            save(run.resolve("passage.f32"), client, Arrays.stream(chunks)
                    .map(c -> "passage: " + MarkdownDocumentChunker.embeddingInput(c)).toList());
        }
    }

    private void save(Path path, EmbeddingClient client, List<String> inputs) throws IOException {
        if (Files.exists(path)) {
            return;
        }
        List<float[]> vectors = client.embed(inputs);
        try (DataOutputStream out = new DataOutputStream(Files.newOutputStream(path))) {
            for (float[] vector : vectors) {
                for (float x : vector) {
                    out.writeFloat(x);
                }
            }
        }
        System.out.println(path.getFileName() + " " + vectors.size());
    }
}
