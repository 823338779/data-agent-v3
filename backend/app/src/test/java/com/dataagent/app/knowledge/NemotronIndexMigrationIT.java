package com.dataagent.app.knowledge;

import java.io.IOException;
import java.util.List;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.FieldValue;
import co.elastic.clients.elasticsearch._types.SortOrder;
import co.elastic.clients.elasticsearch.core.BulkRequest;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.Hit;
import com.dataagent.app.config.RagConfiguration;
import com.dataagent.app.config.RagProperties;
import com.dataagent.model.knowledge.ElasticsearchChunkDocument;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 仅显式执行。源索引只读，按快照重算并写入全新索引，不切换应用配置。 */
final class NemotronIndexMigrationIT {

    @Test
    void copyWithPassageEmbeddings() throws IOException {
        String source = System.getProperty("nemotron.source", "");
        String target = System.getProperty("nemotron.target", "");
        assertTrue(source.matches("[a-z0-9][a-z0-9._-]*"), "必须指定单个源索引 nemotron.source");
        assertTrue(target.matches("[a-z0-9][a-z0-9._-]*"), "必须指定新索引 nemotron.target");
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(RagConfiguration.class)
                .web(WebApplicationType.NONE)
                .properties("spring.config.additional-location=optional:file:../../.env[.properties]").run()) {
            RagProperties properties = context.getBean(RagProperties.class);
            ElasticsearchClient client = context.getBean(ElasticsearchClient.class);
            assertFalse(client.indices().exists(e -> e.index(target)).value(), "目标索引已存在，停止迁移");
            long expected = client.count(c -> c.index(source)).count();
            assertTrue(expected > 0, "源索引没有分块");
            properties.getElasticsearch().setIndexName(target);
            new ElasticsearchKnowledgeIndex(client, properties).ensureIndexExists();
            EmbeddingClient embedding = new OpenRouterEmbeddingClient(properties);
            String pit = client.openPointInTime(p -> p.index(source).keepAlive(t -> t.time("5m"))).id();
            try {
                List<FieldValue> after = List.of();
                while (true) {
                    String page = pit;
                    SearchRequest.Builder request = new SearchRequest.Builder()
                            .pit(p -> p.id(page).keepAlive(t -> t.time("5m")))
                            .allowPartialSearchResults(false).size(128)
                            .source(s -> s.filter(f -> f.excludes("embedding")))
                            .sort(s -> s.field(f -> f.field("_shard_doc").order(SortOrder.Asc)));
                    if (!after.isEmpty()) {
                        request.searchAfter(after);
                    }
                    SearchResponse<ElasticsearchChunkDocument> result =
                            client.search(request.build(), ElasticsearchChunkDocument.class);
                    pit = result.pitId();
                    List<Hit<ElasticsearchChunkDocument>> hits = result.hits().hits();
                    if (hits.isEmpty()) {
                        break;
                    }
                    copyPage(client, embedding, target, hits);
                    after = hits.get(hits.size() - 1).sort();
                }
            } finally {
                String lastPage = pit;
                client.closePointInTime(p -> p.id(lastPage));
            }
            client.indices().refresh(r -> r.index(target));
            assertEquals(expected, client.count(c -> c.index(target)).count());
            assertEquals(expected, client.count(c -> c.index(target).query(q -> q.term(t ->
                    t.field("embedding_prefixed").value(true)))).count());
            System.out.printf("Verified %d chunks: %s -> %s%n", expected, source, target);
        }
    }

    private void copyPage(ElasticsearchClient client, EmbeddingClient embedding, String target,
            List<Hit<ElasticsearchChunkDocument>> hits) throws IOException {
        List<String> texts = hits.stream().map(Hit::source).map(doc -> MarkdownDocumentChunker.embeddingInput(
                doc.getDocumentTitle(), doc.getHeadingPath(), doc.getContent())).toList();
        List<float[]> vectors = embedding.embedDocuments(texts);
        BulkRequest.Builder bulk = new BulkRequest.Builder();
        for (int i = 0; i < hits.size(); i++) {
            Hit<ElasticsearchChunkDocument> hit = hits.get(i);
            ElasticsearchChunkDocument doc = hit.source();
            doc.setEmbedding(ElasticsearchKnowledgeIndex.toFloatList(vectors.get(i)));
            doc.setEmbeddingPrefixed(true);
            bulk.operations(op -> op.create(c -> c.index(target).id(hit.id()).document(doc)));
        }
        assertFalse(client.bulk(bulk.build()).errors(), "部分分块未写入，请勿切换索引");
    }
}
