package com.dataagent.app.config;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentState;
import com.dataagent.model.knowledge.KnowledgeBaseSummary;
import com.dataagent.model.knowledge.KnowledgeCatalogProvider;
import com.dataagent.model.knowledge.KnowledgeRetriever;
import com.dataagent.model.tool.AgentTool;
import com.dataagent.runtime.agent.ReactAgent;
import com.dataagent.runtime.agent.RunExecution;
import com.dataagent.runtime.hook.AgentHooks;
import com.dataagent.runtime.interceptor.ModelInterceptor;
import com.dataagent.runtime.prompt.KnowledgeContext;
import com.dataagent.runtime.toolexecutor.ToolExecutor;
import com.dataagent.tool.knowledge.SearchKnowledgeTool;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.execution.DefaultToolExecutionExceptionProcessor;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import reactor.core.publisher.Flux;

import static org.junit.jupiter.api.Assertions.*;

class KnowledgeToolScopeTest {
    @Test
    void concurrentAccountsGetIndependentToolDescriptionsOnTheSameAgent() {
        try (AnnotationConfigApplicationContext spring = new AnnotationConfigApplicationContext()) {
            spring.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", Map.of("app.rag.enabled", "true")));
            KnowledgeRetriever retriever = (id, query, kb, limit) -> List.of();
            spring.addBeanFactoryPostProcessor(factory -> factory.registerSingleton("knowledgeRetriever", retriever));
            spring.registerBean(KnowledgeCatalogProvider.class, () -> id -> List.of(
                    new KnowledgeBaseSummary(UUID.randomUUID(), "知识库-" + id, "口径", 3, Instant.EPOCH)));
            spring.register(RagConfiguration.class, AgentHooks.class);
            spring.refresh();

            Map<UUID, ToolCallback> seen = new ConcurrentHashMap<>();
            ModelInterceptor capture = (context, prompt, next) -> {
                ToolCallingChatOptions options = (ToolCallingChatOptions) prompt.getOptions();
                ToolCallback tool = options.getToolCallbacks().get(0);
                assertSame(context.tools().get(SearchKnowledgeTool.NAME), tool);
                assertEquals("规则", prompt.getInstructions().get(0).getText());
                seen.put(context.identity().userId(), tool);
                return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("完成")))));
            };
            AgentHooks hooks = spring.getBean(AgentHooks.class);
            ToolExecutor executor = new ToolExecutor(new DefaultToolExecutionExceptionProcessor(false), hooks, List.of());
            ReactAgent agent = new ChatConfiguration().chatAgent(Optional.of(prompt -> fail("不应访问外部模型")), hooks,
                    List.of(spring.getBean(KnowledgeContext.class), capture), executor, spring.getBeanProvider(AgentTool.class));
            UUID first = UUID.randomUUID();
            UUID second = UUID.randomUUID();
            CompletableFuture.allOf(CompletableFuture.runAsync(() -> run(agent, first)),
                    CompletableFuture.runAsync(() -> run(agent, second))).join();

            assertNotSame(seen.get(first), seen.get(second));
            for (UUID userId : List.of(first, second)) {
                String description = seen.get(userId).getToolDefinition().description();
                assertTrue(description.contains("知识库-" + userId));
                assertFalse(description.contains("知识库-" + (userId.equals(first) ? second : first)));
            }
        }
    }

    private void run(ReactAgent agent, UUID userId) {
        RunExecution run = new RunExecution(new AccountIdentity(userId), "session", userId.toString(), Map.of(), event -> {}, null);
        agent.run(run, new AgentState(List.of(new SystemMessage("规则"))), "问题", null);
    }
}
