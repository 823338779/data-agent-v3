package com.dataagent.app.config;

import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.tool.AgentTool;
import com.dataagent.persistence.service.UserMemoryPersistenceService;
import com.dataagent.runtime.agent.ReactAgent;
import com.dataagent.runtime.agent.RunExecution;
import com.dataagent.runtime.hook.AgentHooks;
import com.dataagent.runtime.interceptor.ModelInterceptor;
import com.dataagent.runtime.persistence.RunExecutionStore;
import com.dataagent.runtime.toolexecutor.ToolExecutor;
import com.dataagent.tool.memory.MemoryDeleteTool;
import com.dataagent.tool.memory.MemorySearchTool;
import com.dataagent.tool.memory.MemoryTool;
import com.dataagent.tool.memory.MemoryUpsertTool;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.execution.DefaultToolExecutionExceptionProcessor;
import org.springframework.ai.tool.function.FunctionToolCallback;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import reactor.core.publisher.Flux;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import com.dataagent.model.agent.RunContext;

import static org.junit.jupiter.api.Assertions.*;

class MemoryToolScopeTest {
    private final JsonMapper json = JsonMapper.builder().build();
    private final CatalogUserMemoryService userMemoryService = new CatalogUserMemoryService();
    private final AnnotationConfigApplicationContext spring = new AnnotationConfigApplicationContext();

    @AfterEach
    void close() {
        spring.close();
    }

    private ReactAgent agent(ModelInterceptor capture) {
        spring.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", Map.of("app.rag.enabled", "false")));
        spring.registerBean(UserMemoryPersistenceService.class, () -> userMemoryService);
        spring.register(MemorySearchTool.class, MemoryUpsertTool.class, MemoryDeleteTool.class,
                com.dataagent.runtime.hookImpl.MemoryTagsHook.class, AgentHooks.class);
        spring.refresh();
        AgentHooks hooks = spring.getBean(AgentHooks.class);
        ToolExecutor executor = new ToolExecutor(new DefaultToolExecutionExceptionProcessor(false), hooks, List.of());
        return new ChatConfiguration().mainAgent(Optional.of(prompt -> fail("不应访问外部模型")), hooks,
                List.of(capture), executor, spring.getBeanProvider(AgentTool.class));
    }

    private void run(ReactAgent agent, UUID userId) {
        RunExecutionStore store = (RunExecutionStore) Proxy.newProxyInstance(RunExecutionStore.class.getClassLoader(),
                new Class<?>[]{RunExecutionStore.class}, (proxy, method, args) -> {
                    assertTrue(List.of("recordAssistantToolRequest", "recordToolResultReceipt").contains(method.getName()));
                    return null;
                });
        AccountToolContext account = new AccountToolContext(userId, null, null, 1L, null);
        RunExecution runExecution = new RunExecution(
                new RunContext(new AccountIdentity(userId), "session", userId.toString(),
                        Map.of(AccountToolContext.TOOL_CONTEXT_KEY, account)),
                event -> {}, store);
        agent.run(runExecution, new AgentLoopState(List.of(new SystemMessage("规则"))), null,
                com.dataagent.model.agent.ReactRunScope.root());
    }

    private Flux<ChatResponse> reply(AssistantMessage message) {
        return Flux.just(new ChatResponse(List.of(new Generation(message))));
    }

    @Test
    void plainSpringCallbackIsExcludedFromAgentTools() {
        spring.registerBean("plain", ToolCallback.class, () -> FunctionToolCallback.builder("plain", () -> "ok")
                .description("普通 Spring 回调").build());
        UUID id = UUID.randomUUID();
        userMemoryService.catalogs.put(id, List.of());
        ReactAgent agent = agent((identity, state, tools, attributes, prompt, next) -> {
            assertFalse(tools.containsKey("plain"));
            ToolCallingChatOptions options = (ToolCallingChatOptions) prompt.getOptions();
            assertTrue(options.getToolCallbacks().stream().noneMatch(tool -> tool.getToolDefinition().name().equals("plain")));
            return reply(new AssistantMessage("完成"));
        });
        run(agent, id);
    }

    @Test
    void catalogIsScopedAndRefreshed() {
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        Map<UUID, ToolCallback> seen = new ConcurrentHashMap<>();
        Map<UUID, List<List<String>>> captured = new ConcurrentHashMap<>();
        for (UUID id : List.of(first, second)) userMemoryService.catalogs.put(id, List.of("共享", "私有\n\"" + id));
        Map<UUID, List<String>> original = Map.copyOf(userMemoryService.catalogs);
        ReactAgent agent = agent((identity, state, tools, attributes, prompt, next) -> {
            UUID id = identity.userId();
            UUID other = first.equals(id) ? second : first;
            ToolCallingChatOptions options = (ToolCallingChatOptions) prompt.getOptions();
            assertEquals(Set.of("memory_search", "memory_upsert", "memory_delete"), options.getToolCallbacks().stream()
                    .map(tool -> tool.getToolDefinition().name()).collect(Collectors.toSet()));
            ToolCallback tool = tools.get(MemorySearchTool.NAME);
            assertEquals("规则", prompt.getInstructions().get(0).getText());
            JsonNode catalog = tagsParameter(tool).at("/items/enum");
            for (ToolCallback callback : options.getToolCallbacks()) {
                assertInstanceOf(MemoryTool.class, callback);
                String schema = callback.getToolDefinition().inputSchema();
                assertFalse(callback.getToolDefinition().description().contains(id.toString()));
                assertFalse(schema.contains(other.toString()));
                assertFalse(schema.contains("正文-"));
                if (callback instanceof MemoryDeleteTool) {
                    assertFalse(schema.contains(id.toString()));
                } else {
                    JsonNode parameter = tagsParameter(callback);
                    assertTrue(parameter.get("description").asString().contains(catalog.toString()));
                    if (callback instanceof MemoryUpsertTool) {
                        assertEquals(catalog, parameter.at("/items/examples"));
                        assertFalse(parameter.get("items").has("enum"));
                    }
                }
            }
            captured.computeIfAbsent(id, key -> new ArrayList<>()).add(List.of(json.treeToValue(catalog, String[].class)));
            if (seen.putIfAbsent(id, tool) == null) {
                userMemoryService.catalogs.put(id, List.of("新标签-" + id));
                AssistantMessage.ToolCall search = new AssistantMessage.ToolCall("c", "function", "memory_search",
                        "{\"tags\":[\"共享\"]}");
                return reply(AssistantMessage.builder().toolCalls(List.of(search)).build());
            }
            ToolResponseMessage response = (ToolResponseMessage) prompt.getInstructions().get(2);
            String text = response.getResults().get(0).toToolResponse().responseData();
            assertTrue(text.contains("正文-" + id));
            assertFalse(text.contains(other.toString()));
            return reply(new AssistantMessage("完成"));
        });
        CompletableFuture.allOf(CompletableFuture.runAsync(() -> run(agent, first)),
                CompletableFuture.runAsync(() -> run(agent, second))).join();
        assertNotSame(seen.get(first), seen.get(second));
        assertEquals(4, userMemoryService.catalogCalls.get());
        for (UUID id : List.of(first, second)) {
            assertEquals(List.of(original.get(id), List.of("新标签-" + id)), captured.get(id));
        }
    }

    @Test
    void deleteOnlyDoesNotLoadTags() {
        spring.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", Map.of("app.rag.enabled", "false")));
        spring.registerBean(UserMemoryPersistenceService.class, () -> userMemoryService);
        spring.register(MemorySearchTool.class, MemoryUpsertTool.class, MemoryDeleteTool.class,
                com.dataagent.runtime.hookImpl.MemoryTagsHook.class, AgentHooks.class);
        spring.refresh();
        AgentHooks hooks = spring.getBean(AgentHooks.class);
        ToolExecutor executor = new ToolExecutor(new DefaultToolExecutionExceptionProcessor(false), hooks, List.of());
        ModelInterceptor capture = (identity, state, tools, attributes, prompt, next) -> {
            assertEquals(Set.of(MemoryDeleteTool.NAME), tools.keySet());
            return reply(new AssistantMessage("完成"));
        };
        ReactAgent deleteOnly = new ReactAgent("delete-only", "规则",
                new com.dataagent.runtime.agent.ModelStreamCaller(prompt -> fail("不应访问外部模型"), List.of(capture)),
                hooks, executor, () -> java.util.stream.Stream.of(spring.getBean(MemoryDeleteTool.class)));
        run(deleteOnly, UUID.randomUUID());
        assertEquals(0, userMemoryService.catalogCalls.get());
    }

    @Test
    void workflowNodeExcludesMemoryWriteTools() {
        ReactAgent agent = agent((identity, state, tools, attributes, prompt, next) -> {
            assertEquals(Set.of(MemorySearchTool.NAME), tools.keySet());
            return reply(new AssistantMessage("完成"));
        });
        UUID id = UUID.randomUUID();
        userMemoryService.catalogs.put(id, List.of());
        run(agent.forNode("planner"), id);
        assertEquals(1, userMemoryService.catalogCalls.get());
    }

    private JsonNode tagsParameter(ToolCallback tool) {
        return json.readTree(tool.getToolDefinition().inputSchema()).at("/properties/tags");
    }

    @Test
    void catalogFailureIsNotAnEmptyAccount() {
        UUID id = UUID.randomUUID();
        AtomicInteger modelCalls = new AtomicInteger();
        ReactAgent agent = agent((identity, state, tools, attributes, prompt, next) -> {
            modelCalls.incrementAndGet();
            if (tools.containsKey(MemorySearchTool.NAME)) {
                JsonNode tags = tagsParameter(tools.get(MemorySearchTool.NAME));
                assertTrue(tags.get("description").asString().contains("[]"));
                assertFalse(tags.get("items").has("enum"));
            }
            return reply(new AssistantMessage("完成"));
        });
        assertThrows(IllegalStateException.class, () -> run(agent, id));
        assertEquals(0, modelCalls.get());
        userMemoryService.catalogCalls.set(0);
        run(agent.forNode("excluded", MemorySearchTool.NAME, MemoryUpsertTool.NAME, MemoryDeleteTool.NAME), id);
        assertEquals(0, userMemoryService.catalogCalls.get());
        userMemoryService.catalogs.put(id, List.of());
        run(agent, id);
        assertEquals(1, userMemoryService.catalogCalls.get());
        assertEquals(2, modelCalls.get());
    }
}
