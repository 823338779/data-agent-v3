package com.dataagent.app.config;

import java.time.Duration;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import com.dataagent.app.knowledge.EmbeddingClient;
import com.dataagent.app.knowledge.ElasticsearchKnowledgeIndex;
import com.dataagent.app.knowledge.HybridKnowledgeRetriever;
import com.dataagent.app.knowledge.KnowledgeIndexStore;
import com.dataagent.app.knowledge.MarkdownDocumentChunker;
import com.dataagent.app.knowledge.OpenRouterEmbeddingClient;
import com.dataagent.model.knowledge.KnowledgeCatalogProvider;
import com.dataagent.model.knowledge.KnowledgeRetriever;
import com.dataagent.persistence.service.KnowledgeBasePersistenceService;
import com.dataagent.persistence.service.KnowledgeDocumentPersistenceService;
import com.dataagent.runtime.hook.KnowledgeRetrievalHook;
import com.dataagent.runtime.interceptor.KnowledgeContextInterceptor;
import com.dataagent.tool.knowledge.SearchKnowledgeTool;
import org.apache.http.HttpHost;
import org.elasticsearch.client.RestClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 装配 Elasticsearch、OpenRouter Embedding、混合检索及运行时 RAG 扩展点。 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(RagProperties.class)
@ConditionalOnProperty(prefix = "app.rag", name = "enabled", havingValue = "true", matchIfMissing = true)
public class RagConfiguration {

    @Bean(destroyMethod = "close")
    RestClient elasticsearchRestClient(RagProperties properties) {
        return RestClient.builder(HttpHost.create(properties.getElasticsearch().getUrl())).build();
    }

    @Bean
    ElasticsearchClient elasticsearchClient(RestClient restClient) {
        RestClientTransport transport = new RestClientTransport(restClient, new JacksonJsonpMapper());
        return new ElasticsearchClient(transport);
    }

    @Bean
    KnowledgeIndexStore knowledgeIndexStore(ElasticsearchClient client, RagProperties properties) {
        RagElasticsearchProperties es = properties.getElasticsearch();
        return new ElasticsearchKnowledgeIndex(
                client,
                es.getIndexName(),
                es.getAnalyzer(),
                properties.getEmbedding().getDimensions());
    }

    @Bean
    EmbeddingClient embeddingClient(RagProperties properties) {
        RagEmbeddingProperties embedding = properties.getEmbedding();
        return new OpenRouterEmbeddingClient(
                embedding.getBaseUrl(),
                embedding.getApiKey(),
                embedding.getModel(),
                embedding.getDimensions(),
                Duration.ofSeconds(embedding.getTimeoutSeconds()),
                embedding.getBatchSize());
    }

    @Bean
    MarkdownDocumentChunker markdownDocumentChunker(RagProperties properties) {
        RagChunkProperties chunk = properties.getChunk();
        return new MarkdownDocumentChunker(chunk.getMaxChars(), chunk.getOverlapChars());
    }

    @Bean
    KnowledgeRetriever knowledgeRetriever(
            KnowledgeBasePersistenceService knowledgeBaseService,
            KnowledgeDocumentPersistenceService documentService,
            KnowledgeIndexStore indexStore,
            EmbeddingClient embeddingClient,
            RagProperties properties) {
        RagRetrievalProperties retrieval = properties.getRetrieval();
        return new HybridKnowledgeRetriever(
                knowledgeBaseService,
                documentService,
                indexStore,
                embeddingClient,
                retrieval.getBm25TopK(),
                retrieval.getBm25MinScore(),
                retrieval.getVectorTopK(),
                retrieval.getVectorMinSimilarity(),
                retrieval.getRrfK());
    }

    @Bean
    SearchKnowledgeTool searchKnowledgeTool(KnowledgeRetriever knowledgeRetriever, RagProperties properties) {
        return new SearchKnowledgeTool(knowledgeRetriever, properties.getRetrieval().getToolDefaultTopK());
    }

    @Bean
    KnowledgeRetrievalHook knowledgeRetrievalHook(KnowledgeRetriever knowledgeRetriever, RagProperties properties) {
        return new KnowledgeRetrievalHook(knowledgeRetriever, properties.getRetrieval().getBeforeAgentTopK());
    }

    @Bean
    KnowledgeContextInterceptor knowledgeContextInterceptor(KnowledgeCatalogProvider catalogProvider) {
        return new KnowledgeContextInterceptor(catalogProvider);
    }
}
