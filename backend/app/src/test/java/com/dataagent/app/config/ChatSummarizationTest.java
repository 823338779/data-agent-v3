package com.dataagent.app.config;

import com.dataagent.model.persistence.CheckpointState;
import com.dataagent.model.persistence.CheckpointState.SystemState;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.config.ChatProperties;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.dataagent.model.agent.AgentEvent;
import com.dataagent.runtime.hook.ModelHook;
import static com.dataagent.app.agent.TestHooks.beforeModel;
import com.dataagent.model.agent.AgentTerminalStatus;
import com.dataagent.model.agent.ToolCallRequestContext;
import com.dataagent.model.api.ChatRequest;
import com.dataagent.app.api.ChatService;
import com.dataagent.app.workflow.WorkflowChatRuntime;
import com.dataagent.runtime.toolexecutor.AgentToolCallingManager;
import com.dataagent.app.PostgresSaver;
import com.dataagent.app.account.AccountService;
import com.dataagent.model.account.AccountToolContext;
import java.util.UUID;
import com.dataagent.model.persistence.RunStartContext;
import com.dataagent.tool.CalculateTool;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.io.support.ResourcePropertySource;
import org.springframework.mock.env.MockEnvironment;
import reactor.core.publisher.Flux;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ChatSummarizationTest {
    private static final UUID USER = UUID.fromString("00000000-0000-0000-0000-000000000001");
    @Test
    void mergesHookUpdatesBeforeTheNextHookAndRetainsThemAcrossToolRounds() {
        ChatModel model = mock(ChatModel.class);
        when(model.call(any(Prompt.class))).thenReturn(response(new AssistantMessage("{\"任务\":\"旧任务已完成\"}")));
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(calculate("first")))
                .thenReturn(Flux.just(response(new AssistantMessage("最终答案"))));

        ModelHook inspectSummary = beforeModel((state, config) -> {
            assertThat(config.threadId()).isEqualTo("session");
            assertThat(config.metadata(ToolCallRequestContext.RUN_ID)).contains("run");
            List<Message> messages = state.messages();
            assertThat(messages).extracting(Message::getText)
                    .contains("历史摘要\n{\"任务\":\"旧任务已完成\"}", "当前问题").doesNotContain("旧问题");
            int round = state.value(ToolCallRequestContext.MODEL_ITERATION, Integer.class).orElseThrow();
            if (round == 2) {
                assertThat(state.value("checkedRound", Integer.class)).contains(1);
                assertThat(messages.get(messages.size() - 1)).isInstanceOf(ToolResponseMessage.class);
            }
            return CompletableFuture.supplyAsync(() -> Map.of("checkedRound", round));
        });
        ModelHook appendInstruction = beforeModel((state, config) -> {
            int round = state.value("checkedRound", Integer.class).orElseThrow();
            return CompletableFuture.completedFuture(round == 1
                    ? Map.of(ModelHook.MESSAGES, List.of(new SystemMessage("保留单位"))) : Map.of());
        });
        runChat(new ChatProperties(null, null, null, 2), model, inspectSummary, appendInstruction);

        ArgumentCaptor<Prompt> requests = ArgumentCaptor.forClass(Prompt.class);
        verify(model, times(2)).stream(requests.capture());
        for (Prompt prompt : requests.getAllValues()) {
            assertThat(prompt.getInstructions()).extracting(Message::getText)
                    .containsOnlyOnce("历史摘要\n{\"任务\":\"旧任务已完成\"}", "当前问题", "保留单位").doesNotContain("旧问题");
        }
    }

    @Test
    void foldsTheEarlierToolBatchIntoThePreviousSummaryAndKeepsTheLatestReceipt() {
        ChatModel model = mock(ChatModel.class);
        when(model.call(any(Prompt.class))).thenReturn(response(new AssistantMessage("{\"结论\":\"先前结论\"}")),
                response(new AssistantMessage("{\"计算\":\"首轮加法得到 3\"}")));
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(calculate("first")))
                .thenReturn(Flux.just(calculate("second"))).thenReturn(Flux.just(response(new AssistantMessage("最终答案"))));
        runChat(new ChatProperties(null, null, null, 3), model);
        ArgumentCaptor<Prompt> summaries = ArgumentCaptor.forClass(Prompt.class);
        verify(model, times(2)).call(summaries.capture());
        assertThat(summaries.getValue().getUserMessage().getText()).contains("先前结论", "first", "calculate", "3")
                .doesNotContain("second", "当前问题");
        ArgumentCaptor<Prompt> requests = ArgumentCaptor.forClass(Prompt.class);
        verify(model, times(3)).stream(requests.capture());
        List<Message> last = requests.getValue().getInstructions();
        assertThat(last).extracting(Message::getText).contains("当前问题", "历史摘要\n{\"结论\":\"先前结论\",\"计算\":\"首轮加法得到 3\"}");
        assertThat(((AssistantMessage) last.get(last.size() - 2)).getToolCalls().get(0).id()).isEqualTo("second");
        assertThat(((ToolResponseMessage) last.get(last.size() - 1)).getResponses().get(0).responseData()).isEqualTo("3");
    }

    @Test
    void sendsOnlyTheSummaryToTheConfiguredOpenRouterModel() throws Exception {
        AtomicReference<JsonNode> request = new AtomicReference<>();
        AtomicReference<String> authorization = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/chat/completions", exchange -> {
            request.set(JsonMapper.builder().build().readTree(exchange.getRequestBody().readAllBytes()));
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            respond(exchange, "application/json", """
                    {"id":"summary","object":"chat.completion","created":1,"model":"test",
                     "choices":[{"index":0,"finish_reason":"stop","message":{"role":"assistant","content":"{\\"结论\\":\\"先前结论\\"}"}}]}
                    """);
        });
        server.start();
        try {
            MockEnvironment env = new MockEnvironment().withProperty("OPENROUTER_API_KEY", "test-summary-key")
                    .withProperty("app.chat.summary.model", "test-summary-model")
                    .withProperty("app.chat.summary.base-url", "http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1");
            ChatProperties properties = bindProperties(env);
            ChatModel main = mock(ChatModel.class);
            when(main.stream(any(Prompt.class))).thenReturn(Flux.just(response(new AssistantMessage("最终答案"))));
            runChat(properties, main);

            assertThat(request.get()).isNotNull();
            assertThat(authorization.get()).isEqualTo("Bearer test-summary-key");
            assertThat(request.get().path("model").asString()).isEqualTo("test-summary-model");
            assertThat(request.get().path("max_tokens").asInt()).isEqualTo(4096);
            assertThat(request.get().path("messages").toString()).contains("旧回答").doesNotContain("当前问题");
            verify(main, never()).call(any(Prompt.class));
            ArgumentCaptor<Prompt> inference = ArgumentCaptor.forClass(Prompt.class);
            verify(main).stream(inference.capture());
            assertThat(inference.getValue().getSystemMessages()).extracting(Message::getText).contains("历史摘要\n{\"结论\":\"先前结论\"}");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void streamsChatThroughOpenRouterAndSummarizesThroughResponses() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicReference<JsonNode> summary = new AtomicReference<>();
        AtomicReference<JsonNode> chat = new AtomicReference<>();
        AtomicReference<String> summaryKey = new AtomicReference<>();
        AtomicReference<String> chatKey = new AtomicReference<>();
        server.createContext("/openai/responses", exchange -> {
            summaryKey.set(exchange.getRequestHeaders().getFirst("Authorization"));
            summary.set(JsonMapper.builder().build().readTree(exchange.getRequestBody().readAllBytes()));
            respond(exchange, "application/json", """
                    {"id":"resp_1","object":"response","created_at":1,"status":"completed","model":"short-model",
                     "parallel_tool_calls":false,"tool_choice":"auto","tools":[],"output":[{"type":"message","id":"msg_1",
                     "role":"assistant","status":"completed","content":[{"type":"output_text","text":"{\\"结论\\":\\"先前结论\\"}","annotations":[]}]}]}
                    """);
        });
        server.createContext("/router/chat/completions", exchange -> {
            chatKey.set(exchange.getRequestHeaders().getFirst("Authorization"));
            chat.set(JsonMapper.builder().build().readTree(exchange.getRequestBody().readAllBytes()));
            respond(exchange, "text/event-stream", """
                    data: {"id":"chat_1","object":"chat.completion.chunk","created":1,"model":"chat-model","choices":[{"index":0,"delta":{"role":"assistant","content":"最终答案"},"finish_reason":null}]}

                    data: {"id":"chat_1","object":"chat.completion.chunk","created":1,"model":"chat-model","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}

                    data: [DONE]

                    """);
        });
        server.start();
        try {
            String host = "http://127.0.0.1:" + server.getAddress().getPort();
            MockEnvironment env = new MockEnvironment()
                    .withProperty("app.chat.model", "chat-model")
                    .withProperty("app.chat.summary.provider", "openai").withProperty("app.chat.summary.model", "short-model")
                    .withProperty("app.chat.providers.openai.protocol", "responses")
                    .withProperty("app.chat.providers.openai.base-url", host + "/openai")
                    .withProperty("app.chat.providers.openai.api-key", "summary-key")
                    .withProperty("app.chat.providers.openrouter.base-url", host + "/router")
                    .withProperty("app.chat.providers.openrouter.api-key", "chat-key");
            runChat(bindProperties(env), null);

            assertThat(summaryKey.get()).isEqualTo("Bearer summary-key");
            assertThat(summary.get().path("model").asString()).isEqualTo("short-model");
            assertThat(summary.get().path("max_output_tokens").asInt()).isEqualTo(4096);
            assertThat(chatKey.get()).isEqualTo("Bearer chat-key");
            assertThat(chat.get().path("model").asString()).isEqualTo("chat-model");
            assertThat(chat.get().path("stream").asBoolean()).isTrue();
            assertThat(chat.get().path("tools").toString()).contains("calculate");
            assertThat(chat.get().path("messages").toString()).contains("先前结论", "当前问题").doesNotContain("旧回答");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void chatAndSummaryUseTheSameOpenRouterModelAndKeyByDefault() throws Exception {
        ChatProperties properties = bindProperties(new MockEnvironment()
                .withProperty("OPENROUTER_API_KEY", "shared-key")
                .withProperty("app.chat.providers.openrouter.model", "shared-model"));
        ChatProperties.ModelEndpoint chat = properties.chatEndpoint();
        assertThat(chat.model()).isEqualTo("shared-model");
        assertThat(chat.apiKey()).isEqualTo("shared-key");
        assertThat(properties.summaryEndpoint()).isEqualTo(chat);
    }

    @Test
    void bothRolesCanUseDifferentModelsAtTheSameCustomProvider() throws Exception {
        ChatProperties properties = bindProperties(new MockEnvironment()
                .withProperty("app.chat.providers.local.protocol", "chat-completions")
                .withProperty("app.chat.providers.local.base-url", "http://127.0.0.1:11434/v1")
                .withProperty("app.chat.providers.local.api-key", "local-key")
                .withProperty("app.chat.provider", "local").withProperty("app.chat.model", "large")
                .withProperty("app.chat.summary.provider", "local").withProperty("app.chat.summary.model", "small"));
        ChatProperties.ModelEndpoint chat = properties.chatEndpoint();
        ChatProperties.ModelEndpoint summary = properties.summaryEndpoint();
        assertThat(chat.model()).isEqualTo("large");
        assertThat(summary.model()).isEqualTo("small");
        assertThat(summary.protocol()).isEqualTo(ChatProperties.Protocol.CHAT_COMPLETIONS);
        assertThat(summary.baseUrl()).isEqualTo(chat.baseUrl());
        assertThat(summary.apiKey()).isEqualTo(chat.apiKey()).isEqualTo("local-key");
    }

    @Test
    void anExplicitSummaryProviderRequiresItsOwnCredentials() throws Exception {
        ChatProperties properties = bindProperties(new MockEnvironment().withProperty("app.chat.summary.provider", "openai")
                .withProperty("app.chat.summary.model", "short-model").withProperty("OPENROUTER_API_KEY", "other-provider-key")
                .withProperty("app.chat.summary.base-url", "http://127.0.0.1:1/v1"));
        assertThatThrownBy(() -> runChat(properties, mock(ChatModel.class)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("openai").hasMessageContaining("api-key");
    }

    private static ChatProperties bindProperties(MockEnvironment env) throws IOException {
        env.getPropertySources().addLast(new ResourcePropertySource("classpath:application.properties"));
        return Binder.get(env).bind("app.chat", ChatProperties.class).get();
    }

    private static void respond(HttpExchange exchange, String contentType, String body) throws IOException {
        try (exchange) {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", contentType);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    private static void runChat(ChatProperties properties, ChatModel model, ModelHook... hooks) {
        DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
        if (model != null) beans.registerSingleton("model", model);
        PostgresSaver saver = mock(PostgresSaver.class);
        when(saver.begin(eq(new AccountIdentity(USER)), eq("session"), any(), any())).thenReturn(new RunStartContext("run",
                new CheckpointState(new SystemState(List.of(new UserMessage("旧问题"), new AssistantMessage("旧回答".repeat(30))), null), Map.of()), true));
        AccountService accounts = mock(AccountService.class);
        when(accounts.toolContext(USER)).thenReturn(new AccountToolContext(USER, null, null, 0, null));
        ChatConfiguration config = new ChatConfiguration();
        AgentToolCallingManager tools = config.agentToolCallingManager(List.of(new CalculateTool()), List.of());
        WorkflowChatRuntime workflows = config.workflowChatRuntime(properties, beans.getBeanProvider(ChatModel.class),
                saver, List.of(), tools, List.of(hooks), List.of(), List.of(), 1, 1);
        ChatService chat = config.chatService(properties, saver, workflows, tools, accounts);
        AgentEvent terminal = chat.stream(new AccountIdentity(USER), new ChatRequest("session", "当前问题")).blockLast(Duration.ofSeconds(10));
        assertThat(terminal.getTerminalStatus()).isEqualTo(AgentTerminalStatus.COMPLETED);
        ArgumentCaptor<CheckpointState> finalState = ArgumentCaptor.forClass(CheckpointState.class);
        verify(saver).finishCompleted(eq(new AccountIdentity(USER)), eq("run"), any(Integer.class), any(Integer.class), finalState.capture(), any());
        List<Message> savedMessages = finalState.getValue().system().messages();
        assertThat(savedMessages).extracting(Message::getText).containsOnlyOnce("最终答案");
        if (hooks.length > 0) assertThat(finalState.getValue().businessData()).containsEntry("checkedRound", 2);
    }

    private static ChatResponse calculate(String id) {
        return response(AssistantMessage.builder().toolCalls(List.of(new AssistantMessage.ToolCall(id, "function",
                "calculate", "{\"operation\":\"ADD\",\"left\":1,\"right\":2}"))).build());
    }

    private static ChatResponse response(AssistantMessage message) {
        return new ChatResponse(List.of(new Generation(message)));
    }
}
