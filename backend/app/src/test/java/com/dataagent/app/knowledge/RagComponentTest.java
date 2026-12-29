package com.dataagent.app.knowledge;

import com.dataagent.runtime.hookImpl.KnowledgeContextHook;
import co.elastic.clients.elasticsearch.ElasticsearchClient;
import com.dataagent.app.config.RagConfiguration;
import com.dataagent.model.account.AccountPrincipal;
import com.dataagent.model.knowledge.KnowledgeChunk;
import com.dataagent.model.knowledge.KnowledgeRetrievalReport;
import com.dataagent.model.knowledge.KnowledgeRetrievalTestRequest;
import com.dataagent.model.knowledge.KnowledgeRetriever;
import com.dataagent.persistence.service.KnowledgeBasePersistenceService;
import com.dataagent.persistence.service.KnowledgeDocumentPersistenceService;
import com.dataagent.persistence.service.UserMemoryPersistenceService;
import com.dataagent.tool.knowledge.SearchKnowledgeTool;
import com.dataagent.tool.skills.FileSystemSkillRegistry;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.io.support.ResourcePropertySource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RagComponentTest {

    @Test
    void embeddingUsesFixedModelAndSharesOpenRouterKeyWithChat() throws IOException {
        ResourcePropertySource properties = new ResourcePropertySource("classpath:application.properties");
        assertEquals("nvidia/nemotron-3.5-embed-1b", properties.getProperty("app.rag.embedding.model"));
        assertEquals("${OPENROUTER_API_KEY:}", properties.getProperty("app.chat.providers.openrouter.api-key"));
        assertEquals("${OPENROUTER_API_KEY:}", properties.getProperty("app.rag.embedding.api-key"));
    }

    @Test
    void scansKnowledgeComponentsByDefaultAndBindsRetrievalAndChunkSettings() {
        try (AnnotationConfigApplicationContext spring = new AnnotationConfigApplicationContext()) {
            spring.registerBean(KnowledgeBasePersistenceService.class, () -> new StubKnowledgeBasePersistenceService(List.of()));
            spring.registerBean(KnowledgeDocumentPersistenceService.class, () -> new InMemoryKnowledgeDocumentService(Map.of()));
            scan(spring, Map.of("app.rag.chunk.max-chars", "4", "app.rag.chunk.overlap-chars", "1",
                    "app.rag.retrieval.bm25-top-k", "7", "app.rag.retrieval.preview-top-k", "3"));

            HybridKnowledgeRetriever retriever = spring.getBean(HybridKnowledgeRetriever.class);
            assertSame(retriever, spring.getBean(KnowledgeRetriever.class));
            UUID userId = UUID.randomUUID();
            KnowledgeRetrievalReport report = spring.getBean(KnowledgeRetrievalTestController.class).test(
                    new AccountPrincipal(userId, "tester", "hash"), new KnowledgeRetrievalTestRequest("口径", null));
            assertEquals(7, report.bm25TopK());
            assertEquals(3, report.topK());
            assertEquals(3, report.bm25RrfK());
            assertEquals(2, report.vectorRrfK());
            assertEquals(0.20f, report.vectorMinSimilarity());
            MarkdownDocumentChunker chunker = spring.getBean(MarkdownDocumentChunker.class);
            List<KnowledgeChunk> chunks = chunker.chunk(userId, UUID.randomUUID(), "库", UUID.randomUUID(), "文档", "abcdefg");
            assertEquals(List.of("abcd", "defg"), chunks.stream().map(KnowledgeChunk::content).toList());
            assertEquals(1, spring.getBeansOfType(KnowledgeContextHook.class).size());
            assertNotSame(spring.getBean(SearchKnowledgeTool.class), spring.getBean(SearchKnowledgeTool.class));
        }
    }

    @Test
    void disablingRagExcludesClientsRetrievalAndAgentExtensions() {
        try (AnnotationConfigApplicationContext spring = new AnnotationConfigApplicationContext()) {
            scan(spring, Map.of("app.rag.enabled", "false"));

            for (Class<?> type : List.of(ElasticsearchClient.class, KnowledgeIndexStore.class, EmbeddingClient.class,
                    MarkdownDocumentChunker.class, KnowledgeRetriever.class, SearchKnowledgeTool.class,
                    KnowledgeContextHook.class, FeishuSyncScheduler.class)) {
                assertTrue(spring.getBeansOfType(type).isEmpty(), type.getSimpleName());
            }
        }
    }

    private void scan(AnnotationConfigApplicationContext spring, Map<String, Object> properties) {
        spring.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", properties));
        spring.registerBean(UserMemoryPersistenceService.class, () -> new UserMemoryPersistenceService(null));
        spring.registerBean(DataSource.class, () -> (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(), new Class<?>[]{DataSource.class}, (proxy, method, args) -> null));
        spring.register(RagConfiguration.class, FileSystemSkillRegistry.class);
        spring.scan(KnowledgeBaseService.class.getPackageName(), KnowledgeContextHook.class.getPackageName(),
                SearchKnowledgeTool.class.getPackageName());
        spring.refresh();
    }
}
