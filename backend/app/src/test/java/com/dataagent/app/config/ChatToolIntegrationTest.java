package com.dataagent.app.config;

import com.dataagent.model.persistence.CheckpointState;

import com.dataagent.model.account.AccountIdentity;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.Map;
import java.util.Optional;

import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.AgentEventTypeEnum;
import com.dataagent.model.agent.AgentTerminalStatus;
import com.dataagent.model.agent.AgentToolCall;
import com.dataagent.model.api.ChatRequest;
import com.dataagent.app.api.ChatService;
import com.dataagent.model.api.ChatToolDescriptor;
import com.dataagent.app.PostgresSaver;

import com.dataagent.app.account.AccountService;
import com.dataagent.model.account.AccountToolContext;
import java.util.UUID;
import com.dataagent.model.persistence.RunStartContext;
import com.dataagent.persistence.entity.MemoryItemEntity;
import com.dataagent.persistence.service.MemoryStoreService;
import com.dataagent.persistence.service.GitChangeSetStore;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.mock.env.MockEnvironment;
import reactor.core.publisher.Flux;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ChatToolIntegrationTest {
    private static final UUID USER = UUID.fromString("00000000-0000-0000-0000-000000000001");
    @Test
    void configurationAdvertisesEachToolOnce() {
        try (AnnotationConfigApplicationContext context = context("http://127.0.0.1:3000/api/v1")) {
            assertThat(context.getBean(ChatService.class).configuration().getTools())
                    .extracting(ChatToolDescriptor::getName)
                    .containsExactlyInAnyOrder("calculate", "current_time", "convert_time_zone",
                            "days_between", "git_branches", "git_list", "git_read", "git_search",
                            "git_begin_edit", "git_edit", "git_diff", "git_commit", "git_discard",
                            "getMemory", "saveMemory", "read_skill", "query_metrics", "query_sql");
        }
    }

    @Test
    void basicToolsAreCallbackBeansAndExecuteWithoutAccountContext() {
        try (AnnotationConfigApplicationContext context = context("http://127.0.0.1:3000/api/v1")) {
            assertThat(context.getBeansOfType(ToolCallback.class).values())
                    .extracting(tool -> tool.getToolDefinition().name()).contains("calculate", "current_time");
            ToolCallback calculator = context.getBean("calculateTool", ToolCallback.class);
            var toolContext = new ToolContext(Map.of());
            assertThat(calculator.call("""
                    {"operation":"ADD","left":0.1,"right":0.2}""", toolContext)).isEqualTo("0.3");
            assertThat(calculator.call("""
                    {"operation":"SUBTRACT","left":2,"right":5}""")).isEqualTo("-3");
            assertThat(calculator.call("""
                    {"operation":"MULTIPLY","left":128,"right":36}""")).isEqualTo("4608");
            assertThat(calculator.call("""
                    {"operation":"DIVIDE","left":1,"right":3}"""))
                    .isEqualTo("0.3333333333333333333333333333333333");
            assertThatThrownBy(() -> calculator.call("""
                    {"operation":"DIVIDE","left":1,"right":0}"""))
                    .isInstanceOf(ArithmeticException.class);
            var schema = JsonMapper.builder().build().readTree(calculator.getToolDefinition().inputSchema());
            assertThat(schema.at("/properties/operation/enum").toString())
                    .contains("ADD", "SUBTRACT", "MULTIPLY", "DIVIDE");

            var before = Instant.now();
            String result = context.getBean("currentTimeTool", ToolCallback.class)
                    .call("{\"zone\":\"Asia/Shanghai\"}", toolContext);
            var time = ZonedDateTime.parse(JsonMapper.builder().build().readTree(result).asString());
            assertThat(time.getZone()).isEqualTo(ZoneId.of("Asia/Shanghai"));
            assertThat(time.toInstant()).isBetween(before, Instant.now());
        }
    }

    @Test
    void routesMemoryToolCallsByNamespaceAndKeyAcrossSessions() {
        try (AnnotationConfigApplicationContext context = context("http://127.0.0.1:3000/api/v1")) {
            String schema = context.getBean("saveMemory", ToolCallback.class).getToolDefinition().inputSchema();
            JsonNode additionalProperties = JsonMapper.builder().build().readTree(schema)
                    .at("/properties/value/additionalProperties");
            assertThat(additionalProperties.isBoolean() && !additionalProperties.asBoolean()).isFalse();

            ChatModel model = context.getBean(ChatModel.class);
            MemoryStoreService store = context.getBean(MemoryStoreService.class);
            MemoryItemEntity item = new MemoryItemEntity();
            item.setValue(Map.of("rules", List.of("简洁")));
            when(store.findValue(USER, List.of("a"), "preferences")).thenReturn(Optional.of(item.getValue()));
            when(model.stream(any(Prompt.class)))
                    .thenReturn(calls(call("saveMemory", """
                            {"namespace":["a"],"key":"preferences","value":{"rules":["简洁"]}}""")), done(),
                            calls(call("getMemory", """
                                    {"namespace":["a"],"key":"preferences"}"""),
                                    call("getMemory", """
                                    {"namespace":["b"],"key":"preferences"}""")), done());
            ChatService chat = context.getBean(ChatService.class);
            assertThat(run(chat, "first").get(0).getResult()).contains("已保存");
            verify(store).put(USER, List.of("a"), "preferences", item.getValue());
            List<AgentToolCall> reads = run(chat, "second");
            assertThat(reads.get(0).getResult()).contains("找到", "简洁");
            assertThat(reads.get(1).getResult()).contains("未找到");
        }
    }

    @Test
    void disconnectAtToolStartStillRunsTheToolAndSavesTheFinalAnswer() {
        try (AnnotationConfigApplicationContext context = context("http://127.0.0.1:3000/api/v1")) {
            AccountIdentity identity = new AccountIdentity(USER);
            ChatModel model = context.getBean(ChatModel.class);
            PostgresSaver saver = context.getBean(PostgresSaver.class);
            when(model.stream(any(Prompt.class))).thenReturn(calls(call("saveMemory", """
                    {"namespace":["report"],"key":"format","value":{"unit":"元"}}""")), done());
            List<AgentEvent> received = context.getBean(ChatService.class)
                    .stream(identity, new ChatRequest("tool-detached", "调用工具"))
                    .takeUntil(event -> event.getType() == AgentEventTypeEnum.TOOL_STARTED)
                    .collectList().block(Duration.ofSeconds(10));
            assertThat(received.get(received.size() - 1).getType()).isEqualTo(AgentEventTypeEnum.TOOL_STARTED);
            verify(saver, timeout(5000)).finishCompleted(eq(identity), eq("run"), anyInt(), anyInt(), any(), any());
            verify(context.getBean(MemoryStoreService.class)).put(USER, List.of("report"), "format", Map.of("unit", "元"));
            verify(saver).appendToolResult(eq(identity), eq("run"), anyInt(), anyInt(), anyInt(), any(),
                    org.mockito.ArgumentMatchers.anyLong());
        }
    }

    @Test
    void pinsTheGiteaCommitPerQuestionAndProcessesMissingBranchThroughExceptionProcessor() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger heads = new AtomicInteger();
        String first = "a".repeat(40);
        String second = "b".repeat(40);
        server.createContext("/api/v1/repos/team/docs/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                String body = path.endsWith("/branches/main")
                        ? "{\"commit\":{\"id\":\"" + (heads.incrementAndGet() == 1 ? first : second) + "\"}}"
                        : "{\"tree\":[{\"path\":\"guide.txt\",\"mode\":\"100644\",\"sha\":\"" + first + "\"}]}";
                if (path.endsWith("/branches")) body = "[{\"name\":\"main\"}]";
                if (path.endsWith("/raw/guide.txt")) body = "hello\n";
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try (AnnotationConfigApplicationContext context = context(
                "http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1")) {
            String target = "\"branch\":\"main\"";
            AssistantMessage.ToolCall list = call("git_list", "{" + target + "}");
            when(context.getBean(ChatModel.class).stream(any(Prompt.class))).thenReturn(
                    calls(call("git_branches", "{}"), list),
                    calls(call("git_read", "{" + target + ",\"path\":\"guide.txt\"}"),
                            call("git_search", "{" + target + ",\"query\":\"hello\"}")), done(),
                    calls(list, call("git_list", "{}")), done());
            ChatService chat = context.getBean(ChatService.class);
            List<AgentToolCall> turn = run(chat, "same-session");
            assertThat(turn.get(0).getResult()).contains("main");
            assertThat(turn.get(1).getResult()).contains(first, "guide.txt");
            assertThat(turn.get(2).getResult()).contains(first, "hello");
            assertThat(turn.get(3).getResult()).contains(first, "matches", "hello");
            List<AgentToolCall> next = run(chat, "same-session");
            assertThat(next.get(0).getResult()).contains(second);
            // Alibaba 将 ToolExecutionException 处理后的文本包装为普通工具响应。
            assertThat(next.get(1).isError()).isFalse();
            assertThat(next.get(1).getResult()).contains("MISSING_REMOTE_INFO", "branch");
            assertThat(heads.get()).isEqualTo(2);
        } finally {
            server.stop(0);
        }
    }

    private static AnnotationConfigApplicationContext context(String apiUrl) {
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.setEnvironment(new MockEnvironment()
                .withProperty("app.chat.max-iterations", "5")
                .withProperty("app.chat.max-tokens-before-summary", "4000")
                .withProperty("app.chat.gitea.api-url", apiUrl)
                .withProperty("app.chat.messages-to-keep", "20"));
        context.getBeanFactory().registerSingleton("memoryStoreService", mock(MemoryStoreService.class));
        context.getBeanFactory().registerSingleton("gitChangeSetStore", mock(GitChangeSetStore.class));
        PostgresSaver saver = mock(PostgresSaver.class);
        when(saver.begin(eq(new AccountIdentity(USER)), any(), any(), any(), eq(false))).thenReturn(new RunStartContext("run", CheckpointState.fromLegacy(Map.of()), false));
        context.registerBean(PostgresSaver.class, () -> saver);
        AccountService accounts = mock(AccountService.class);
        when(accounts.toolContext(USER)).thenReturn(new AccountToolContext(USER, "team/docs", "account-secret", 1, null));
        context.registerBean(AccountService.class, () -> accounts);
        context.registerBean(ChatModel.class, () -> mock(ChatModel.class));
        context.register(ChatConfiguration.class);
        context.scan("com.dataagent.tool", "com.dataagent.runtime.skills");
        context.refresh();
        return context;
    }

    private static AssistantMessage.ToolCall call(String name, String input) {
        return new AssistantMessage.ToolCall(name + "-" + input.hashCode(), "function", name, input);
    }

    private static Flux<ChatResponse> calls(AssistantMessage.ToolCall... calls) {
        AssistantMessage message = AssistantMessage.builder().toolCalls(List.of(calls)).build();
        return Flux.just(new ChatResponse(List.of(new Generation(message))));
    }

    private static Flux<ChatResponse> done() {
        return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("完成")))));
    }

    private static List<AgentToolCall> run(ChatService chat, String sessionId) {
        List<AgentEvent> events = chat.stream(new AccountIdentity(USER), new ChatRequest(sessionId, "调用工具"))
                .collectList().block(Duration.ofSeconds(10));
        assertThat(events.get(events.size() - 1).getTerminalStatus()).isEqualTo(AgentTerminalStatus.COMPLETED);
        return events.stream().filter(event -> event.getType() == AgentEventTypeEnum.TOOL_COMPLETED)
                .map(AgentEvent::getToolCall).toList();
    }
}
