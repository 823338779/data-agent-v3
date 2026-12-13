package com.dataagent.app.knowledge;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import com.dataagent.app.config.RagConfiguration;
import com.dataagent.app.config.RagProperties;
import com.dataagent.app.config.RagRetrievalProperties;
import com.dataagent.model.knowledge.KnowledgeChunk;
import com.dataagent.model.knowledge.KnowledgeRetrievalCandidate;
import com.dataagent.model.knowledge.KnowledgeRetrievalReport;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 仅显式运行实测时连接 ES 和 Embedding 服务。索引只包含实验文档。 */
final class RetrievalCapture {

    static InMemoryKnowledgeDocumentService indexedDocuments(List<KnowledgeChunk> chunks) {
        UUID user = chunks.get(0).userId();
        UUID kb = chunks.get(0).knowledgeBaseId();
        List<KnowledgeChunk> firstChunks = chunks.stream().filter(c -> c.chunkIndex() == 0).toList();
        UUID[] ids = firstChunks.stream().map(KnowledgeChunk::documentId).toArray(UUID[]::new);
        InMemoryKnowledgeDocumentService documents = InMemoryKnowledgeDocumentService.indexed(user, kb, ids);
        for (KnowledgeChunk chunk : firstChunks) {
            documents.findByIdAndUser(chunk.documentId(), kb, user).orElseThrow().setContentHash(chunk.contentHash());
        }
        return documents;
    }

    static Map<String, RetrievalRanking> collect(String corpus, List<String> queries) throws IOException {
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(RagConfiguration.class)
                .web(WebApplicationType.NONE)
                .properties("spring.config.additional-location=optional:file:../../.env[.properties]").run()) {
            RagProperties properties = context.getBean(RagProperties.class);
            ElasticsearchClient client = context.getBean(ElasticsearchClient.class);
            String indexName = "agent_rrf_eval_" + UUID.randomUUID();
            properties.getElasticsearch().setIndexName(indexName);
            ElasticsearchKnowledgeIndex index = new ElasticsearchKnowledgeIndex(client, properties, false);
            UUID user = UUID.randomUUID();
            UUID kb = UUID.randomUUID();
            UUID document = UUID.randomUUID();
            List<KnowledgeChunk> chunks = new MarkdownDocumentChunker(properties)
                    .chunk(user, kb, "实验库", document, "青岚商城数据字典", corpus);
            assertEquals(chunks.size(), chunks.stream().map(KnowledgeChunk::headingPath).distinct().count());

            RagRetrievalProperties settings = properties.getRetrieval();
            settings.setVectorMinSimilarity(0.55f);
            System.out.printf("ES %s, %s, %s (%d), chunks=%d, BM25=%d/%s, vector=%d/%s%n",
                    client.info().version().number(), properties.getElasticsearch().getAnalyzer(),
                    properties.getEmbedding().getModel(), properties.getEmbedding().getDimensions(), chunks.size(),
                    settings.getBm25TopK(), settings.getBm25MinScore(),
                    settings.getVectorTopK(), settings.getVectorMinSimilarity());
            EmbeddingClient embedding = new OpenRouterEmbeddingClient(properties);
            List<float[]> vectors = embedding.embed(chunks.stream().map(MarkdownDocumentChunker::embeddingInput).toList());
            HybridKnowledgeRetriever retriever = new HybridKnowledgeRetriever(
                    new StubKnowledgeBasePersistenceService(List.of(kb)),
                    indexedDocuments(chunks), index, embedding::embed, properties);

            index.ensureIndexExists();
            try {
                index.replaceDocumentChunks(user, document, chunks, vectors);
                Map<String, RetrievalRanking> rankings = new LinkedHashMap<>();
                for (String query : queries) {
                    KnowledgeRetrievalReport report = retriever.preview(user, query, kb, 5);
                    RetrievalRanking ranking = RetrievalRanking.from(report.candidates());
                    assertEquals(report.candidates().stream().limit(report.returnedCount())
                            .map(KnowledgeRetrievalCandidate::headingPath).toList(),
                            ranking.adjustVector(report.bm25RrfK(), report.vectorRrfK(), 1.0), query);
                    rankings.put(query, ranking);
                }
                return rankings;
            } finally {
                client.indices().delete(request -> request.index(indexName));
            }
        }
    }
}
