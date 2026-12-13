package com.dataagent.app.knowledge;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.FieldValue;
import co.elastic.clients.elasticsearch._types.Refresh;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch._types.query_dsl.TextQueryType;
import co.elastic.clients.elasticsearch.core.BulkRequest;
import co.elastic.clients.elasticsearch.core.BulkResponse;
import co.elastic.clients.elasticsearch.core.DeleteByQueryResponse;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.Hit;
import com.dataagent.app.config.RagProperties;
import com.dataagent.model.knowledge.ElasticsearchChunkDocument;
import com.dataagent.model.knowledge.KnowledgeChunk;
import com.dataagent.model.knowledge.RankedKnowledgeHit;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.util.Assert;

/** 基于官方 elasticsearch-java 客户端的索引管理与双路检索实现。 */
@Component("knowledgeIndexStore")
@ConditionalOnProperty(prefix = "app.rag", name = "enabled", havingValue = "true", matchIfMissing = true)
public class ElasticsearchKnowledgeIndex implements KnowledgeIndexStore {

    private final ElasticsearchClient client;
    private final String indexName;
    private final String analyzer;
    private final int dimensions;
    private final boolean embeddingPrefixed;
    private volatile boolean indexVerified;

    @Autowired
    public ElasticsearchKnowledgeIndex(ElasticsearchClient client, RagProperties properties) {
        this(client, properties, true);
    }

    ElasticsearchKnowledgeIndex(ElasticsearchClient client, RagProperties properties, boolean embeddingPrefixed) {
        this.client = client;
        this.embeddingPrefixed = embeddingPrefixed;
        this.indexName = properties.getElasticsearch().getIndexName();
        this.analyzer = properties.getElasticsearch().getAnalyzer();
        this.dimensions = properties.getEmbedding().getDimensions();
    }

    @Override
    public void ensureIndexExists() {
        if (indexVerified) {
            return;
        }
        synchronized (this) {
            if (indexVerified) {
                return;
            }
            try {
                boolean exists = client.indices().exists(e -> e.index(indexName)).value();
                if (!exists) {
                    client.indices().create(c -> c
                            .index(indexName)
                            .mappings(m -> m
                                    .properties("user_id", p -> p.keyword(k -> k))
                                    .properties("knowledge_base_id", p -> p.keyword(k -> k))
                                    .properties("knowledge_base_name", p -> p.keyword(k -> k))
                                    .properties("document_id", p -> p.keyword(k -> k))
                                    .properties("document_title", p -> p.text(t -> t
                                            .analyzer(analyzer)
                                            .fields("keyword", f -> f.keyword(k -> k))))
                                    .properties("heading_path", p -> p.text(t -> t.analyzer(analyzer)))
                                    .properties("chunk_index", p -> p.integer(i -> i))
                                    .properties("content_hash", p -> p.keyword(k -> k))
                                    .properties("content", p -> p.text(t -> t.analyzer(analyzer)))
                                    .properties("embedding_prefixed", p -> p.boolean_(b -> b))
                                    .properties("embedding", p -> p.denseVector(d -> d
                                            .dims(dimensions)
                                            .index(true)
                                            .similarity("cosine")))
                                    .properties("updated_at", p -> p.date(d -> d))));
                }
                indexVerified = true;
            } catch (IOException failure) {
                throw new IllegalStateException("初始化 Elasticsearch 索引失败：" + failure.getMessage(), failure);
            }
        }
    }

    @Override
    public void replaceDocumentChunks(UUID userId, UUID documentId, List<KnowledgeChunk> chunks, List<float[]> vectors) {
        Assert.isTrue(chunks.size() == vectors.size(), "分块数与向量数不匹配");
        ensureIndexExists();
        deleteByDocument(userId, documentId);
        if (chunks.isEmpty()) {
            return;
        }
        String updatedAt = Instant.now().toString();
        BulkRequest.Builder bulk = new BulkRequest.Builder().refresh(Refresh.WaitFor);
        for (int i = 0; i < chunks.size(); i++) {
            KnowledgeChunk chunk = chunks.get(i);
            ElasticsearchChunkDocument doc = toDocument(chunk, vectors.get(i), updatedAt);
            bulk.operations(op -> op.index(idx -> idx
                    .index(indexName)
                    .id(chunk.chunkId())
                    .document(doc)));
        }
        try {
            BulkResponse response = client.bulk(bulk.build());
            if (response.errors()) {
                throw new IllegalStateException("写入 Elasticsearch 分块存在失败项");
            }
        } catch (IOException failure) {
            throw new IllegalStateException("写入 Elasticsearch 分块失败：" + failure.getMessage(), failure);
        }
    }

    @Override
    public void deleteByDocument(UUID userId, UUID documentId) {
        ensureIndexExists();
        try {
            DeleteByQueryResponse result = client.deleteByQuery(d -> d
                    .index(indexName)
                    .refresh(true)
                    .query(q -> q.bool(b -> b
                            .filter(f -> f.term(t -> t.field("user_id").value(userId.toString())))
                            .filter(f -> f.term(t -> t.field("document_id").value(documentId.toString()))))));
            if (Boolean.TRUE.equals(result.timedOut()) || !result.failures().isEmpty()
                    || (result.versionConflicts() != null && result.versionConflicts() > 0)) {
                throw new IllegalStateException("Elasticsearch 未能清除全部旧分块");
            }
        } catch (IOException failure) {
            throw new IllegalStateException("清理 Elasticsearch 文档分块失败：" + failure.getMessage(), failure);
        }
    }

    @Override
    public void deleteByKnowledgeBase(UUID userId, UUID knowledgeBaseId) {
        ensureIndexExists();
        try {
            client.deleteByQuery(d -> d
                    .index(indexName)
                    .refresh(true)
                    .query(q -> q.bool(b -> b
                            .filter(f -> f.term(t -> t.field("user_id").value(userId.toString())))
                            .filter(f -> f.term(t -> t.field("knowledge_base_id").value(knowledgeBaseId.toString()))))));
        } catch (IOException failure) {
            throw new IllegalStateException("清理 Elasticsearch 知识库分块失败：" + failure.getMessage(), failure);
        }
    }

    @Override
    public List<RankedKnowledgeHit> searchBm25(UUID userId, List<UUID> knowledgeBaseIds, String query,
            int topK, double minScore) {
        ensureIndexExists();
        List<Query> filters = scopeFilters(userId, knowledgeBaseIds);
        try {
            SearchResponse<ElasticsearchChunkDocument> response = client.search(s -> s
                            .index(indexName)
                            .size(topK)
                            .minScore(minScore)
                            .source(src -> src.filter(f -> f.excludes("embedding")))
                            .query(q -> q.bool(b -> b
                                    .filter(filters)
                                    .must(m -> m.multiMatch(mm -> mm
                                            .query(query)
                                            // BM25 计分规则
                                            .fields("document_title^2.0", "heading_path^1.5", "content^1.0")
                                            .type(TextQueryType.BestFields))))),
                    ElasticsearchChunkDocument.class);
            return mapHits(response);
        } catch (IOException failure) {
            throw new IllegalStateException("Elasticsearch BM25 检索失败：" + failure.getMessage(), failure);
        }
    }

    @Override
    public List<RankedKnowledgeHit> searchKnn(UUID userId, List<UUID> knowledgeBaseIds, float[] queryVector,
            int topK, float minSimilarity) {
        ensureIndexExists();
        // 旧分块没有前缀标记，重算向量前仍可参与 BM25。
        List<Query> filters = new ArrayList<>(scopeFilters(userId, knowledgeBaseIds));
        Query prefixed = Query.of(q -> q.term(t -> t.field("embedding_prefixed").value(true)));
        filters.add(embeddingPrefixed ? prefixed : Query.of(q -> q.bool(b -> b.mustNot(prefixed))));
        List<Float> vectorList = toFloatList(queryVector);
        int numCandidates = Math.max(topK * 3, 60);
        try {
            SearchResponse<ElasticsearchChunkDocument> response = client.search(s -> s
                            .index(indexName)
                            .size(topK)
                            .source(src -> src.filter(f -> f.excludes("embedding")))
                            .knn(k -> k
                                    .field("embedding")
                                    .queryVector(vectorList)
                                    .k(topK)
                                    .numCandidates(numCandidates)
                                    .similarity(minSimilarity)
                                    .filter(filters)),
                    ElasticsearchChunkDocument.class);
            return mapHits(response);
        } catch (IOException failure) {
            throw new IllegalStateException("Elasticsearch kNN 检索失败：" + failure.getMessage(), failure);
        }
    }

    private static List<Query> scopeFilters(UUID userId, List<UUID> knowledgeBaseIds) {
        List<FieldValue> kbValues = knowledgeBaseIds.stream()
                .map(id -> FieldValue.of(id.toString()))
                .toList();
        return List.of(
                Query.of(q -> q.term(t -> t.field("user_id").value(userId.toString()))),
                Query.of(q -> q.terms(t -> t.field("knowledge_base_id").terms(tv -> tv.value(kbValues))))
        );
    }

    private static List<RankedKnowledgeHit> mapHits(SearchResponse<ElasticsearchChunkDocument> response) {
        List<RankedKnowledgeHit> hits = new ArrayList<>();
        for (Hit<ElasticsearchChunkDocument> hit : response.hits().hits()) {
            ElasticsearchChunkDocument source = hit.source();
            if (source == null) {
                continue;
            }
            hits.add(new RankedKnowledgeHit(
                    hit.id(),
                    UUID.fromString(source.getKnowledgeBaseId()),
                    source.getKnowledgeBaseName(),
                    UUID.fromString(source.getDocumentId()),
                    source.getDocumentTitle(),
                    source.getHeadingPath() == null ? "" : source.getHeadingPath(),
                    source.getContent(),
                    hit.score() == null ? 0.0 : hit.score(),
                    source.getContentHash()));
        }
        return hits;
    }

    private ElasticsearchChunkDocument toDocument(KnowledgeChunk chunk, float[] vector, String updatedAt) {
        ElasticsearchChunkDocument doc = new ElasticsearchChunkDocument();
        doc.setUserId(chunk.userId().toString());
        doc.setKnowledgeBaseId(chunk.knowledgeBaseId().toString());
        doc.setKnowledgeBaseName(chunk.knowledgeBaseName());
        doc.setDocumentId(chunk.documentId().toString());
        doc.setDocumentTitle(chunk.documentTitle());
        doc.setHeadingPath(chunk.headingPath());
        doc.setChunkIndex(chunk.chunkIndex());
        doc.setContent(chunk.content());
        doc.setContentHash(chunk.contentHash());
        doc.setEmbedding(toFloatList(vector));
        doc.setEmbeddingPrefixed(embeddingPrefixed);
        doc.setUpdatedAt(updatedAt);
        return doc;
    }

    static List<Float> toFloatList(float[] vector) {
        List<Float> list = new ArrayList<>(vector.length);
        for (float value : vector) {
            list.add(value);
        }
        return list;
    }
}
