package com.dataagent.app.config;

import com.dataagent.runtime.hookImpl.KnowledgeContextHook;
import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.knowledge.KnowledgeBaseSummary;
import com.dataagent.model.knowledge.KnowledgeCatalogProvider;
import com.dataagent.model.knowledge.KnowledgeRetriever;
import com.dataagent.model.knowledge.SearchKnowledgeArguments;
import com.dataagent.model.tool.AgentTool;
import com.dataagent.runtime.agent.ReactAgent;
import com.dataagent.runtime.agent.RunExecution;
import com.dataagent.runtime.hook.AgentHooks;
import com.dataagent.runtime.interceptor.ModelInterceptor;
import com.dataagent.runtime.toolexecutor.ToolExecutor;
import com.dataagent.tool.knowledge.SearchKnowledgeTool;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.execution.DefaultToolExecutionExceptionProcessor;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import reactor.core.publisher.Flux;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import com.dataagent.model.agent.RunContext;

import static org.junit.jupiter.api.Assertions.*;

class KnowledgeToolScopeTest {
    @Test
    void toolUsesItsOwnConfiguredLimitWhenTopKIsOmitted() {
        try (AnnotationConfigApplicationContext spring = new AnnotationConfigApplicationContext()) {
            spring.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", Map.of(
                    "app.rag.retrieval.preview-top-k", "3", "app.rag.retrieval.tool-default-top-k", "7")));
            AtomicInteger requestedLimit = new AtomicInteger();
            spring.registerBean(KnowledgeRetriever.class, () -> (id, query, kb, limit) -> {
                requestedLimit.set(limit);
                return List.of();
            });
            spring.scan(SearchKnowledgeTool.class.getPackageName());
            spring.refresh();

            AccountToolContext account = new AccountToolContext(UUID.randomUUID(), "repo", "token", 1L, null);
            spring.getBean(SearchKnowledgeTool.class).execute(new SearchKnowledgeArguments("问题", null, null),
                    new ToolContext(Map.of(AccountToolContext.TOOL_CONTEXT_KEY, account)));
            assertEquals(7, requestedLimit.get());
        }
    }

    @Test
    void concurrentAccountsGetIndependentKnowledgeBaseChoicesOnTheSameAgent() {
        try (AnnotationConfigApplicationContext spring = new AnnotationConfigApplicationContext()) {
            UUID first = UUID.randomUUID();
            UUID second = UUID.randomUUID();
            Map<UUID, UUID> baseIds = Map.of(first, UUID.randomUUID(), second, UUID.randomUUID());
            spring.registerBean(KnowledgeRetriever.class, () -> (id, query, kb, limit) ->
                    fail("加载工具目录时不应检索知识库正文"));
            spring.registerBean(KnowledgeCatalogProvider.class, () -> id -> List.of(
                    new KnowledgeBaseSummary(baseIds.get(id), "知识库-" + id, "口径", 3, Instant.EPOCH)));
            spring.register(AgentHooks.class, KnowledgeContextHook.class, SearchKnowledgeTool.class);
            spring.refresh();

            Map<UUID, ToolCallback> seen = new ConcurrentHashMap<>();
            ModelInterceptor capture = (identity, state, tools, attributes, prompt, next) -> {
                ToolCallingChatOptions options = (ToolCallingChatOptions) prompt.getOptions();
                ToolCallback tool = options.getToolCallbacks().get(0);
                assertSame(tools.get(SearchKnowledgeTool.NAME), tool);
                assertEquals("规则", prompt.getInstructions().get(0).getText());
                seen.put(identity.userId(), tool);
                return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("完成")))));
            };
            AgentHooks hooks = spring.getBean(AgentHooks.class);
            ToolExecutor executor = new ToolExecutor(new DefaultToolExecutionExceptionProcessor(false), hooks, List.of());
            ReactAgent agent = new ChatConfiguration().mainAgent(Optional.of(prompt -> fail("不应访问外部模型")), hooks,
                    List.of(capture), executor, spring.getBeanProvider(AgentTool.class));
            CompletableFuture.allOf(CompletableFuture.runAsync(() -> run(agent, first)),
                    CompletableFuture.runAsync(() -> run(agent, second))).join();

            assertNotSame(seen.get(first), seen.get(second));
            JsonMapper json = JsonMapper.builder().build();
            for (UUID userId : List.of(first, second)) {
                JsonNode field = json.readTree(seen.get(userId).getToolDefinition().inputSchema())
                        .at("/properties/knowledgeBaseId");
                assertEquals(json.valueToTree(List.of(baseIds.get(userId).toString())), field.get("enum"));
                String description = field.get("description").asString();
                assertTrue(description.contains("知识库-" + userId));
                UUID other = userId.equals(first) ? second : first;
                assertFalse(description.contains("知识库-" + other));
                assertFalse(description.contains(baseIds.get(other).toString()));
            }
        }
    }

    private void run(ReactAgent agent, UUID userId) {
        RunExecution runExecution = new RunExecution(
                new RunContext(new AccountIdentity(userId), "session", userId.toString(), Map.of()),
                event -> {}, null);
        agent.run(runExecution, new AgentLoopState(List.of(new SystemMessage("规则"))), null,
                com.dataagent.model.agent.ReactRunScope.root());
    }
}
