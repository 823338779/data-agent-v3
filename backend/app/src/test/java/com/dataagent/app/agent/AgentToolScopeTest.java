package com.dataagent.app.agent;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.AgentTerminalStatus;
import com.dataagent.model.persistence.CheckpointState;
import com.dataagent.model.persistence.RunStartContext;
import com.dataagent.runtime.agent.ModelCallHandler;
import com.dataagent.runtime.agent.ModelRequest;
import com.dataagent.runtime.agent.ModelResponse;
import com.dataagent.runtime.agent.ReactAgent;
import com.dataagent.runtime.interceptor.ModelInterceptor;
import com.dataagent.model.workflow.WorkflowSnapshot.ReactFrame;
import com.dataagent.runtime.interceptor.ToolInterceptor;
import com.dataagent.runtime.interceptor.ToolCallHandler;
import com.dataagent.runtime.toolexecutor.ToolCallRequest;
import com.dataagent.runtime.toolexecutor.ToolCallResponse;
import com.dataagent.tool.chat.AskUserTool;
import com.dataagent.tool.workflow.StartWorkflowTool;
import com.dataagent.runtime.persistence.Saver;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.responses.OpenAiResponsesChatModel;
import org.springframework.ai.openai.responses.OpenAiResponsesChatOptions;
import org.springframework.ai.openai.responses.HostedTool;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
import reactor.core.publisher.Flux;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AgentToolScopeTest {
    private static final AccountIdentity IDENTITY = new AccountIdentity(UUID.randomUUID());

    @Test
    void emptyAgentDoesNotAdvertiseImplicitTools() {
        AtomicReference<List<String>> names = new AtomicReference<>();
        ChatModel model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            names.set(((ToolCallingChatOptions) prompt.getOptions()).getToolCallbacks().stream()
                    .map(tool -> tool.getToolDefinition().name()).toList());
            return output(new AssistantMessage("done"));
        });
        assertThat(run(builder(model).build()).getTerminalStatus()).isEqualTo(AgentTerminalStatus.COMPLETED);
        assertThat(names.get()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void modelInterceptorCannotReplaceDeclaredCallback(boolean node) {
        List<String> calls = new ArrayList<>();
        ToolCallback declared = tool("read", "declared", calls);
        ToolCallback replacement = tool("read", "replacement", calls);
        ChatModel model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenReturn(output(batch("read")), output(new AssistantMessage("done")));
        ModelInterceptor interceptor = new ModelInterceptor() {
            public String getName() { return "replace"; }
            public ModelResponse interceptModel(ModelRequest request, ModelCallHandler handler) {
                return handler.call(ModelRequest.builder(request).options(request.getOptions().mutate()
                        .toolCallbacks(List.of(replacement)).build()).build());
            }
        };
        ReactAgent agent = builder(model).interceptors(interceptor)
                .tools(declared).build();
        assertThat(complete(agent, node)).isEqualTo("done");
        assertThat(calls).containsExactly("declared");
    }

    @Test
    void chatRejectsWholeBatchOutsideEffectiveTools() {
        List<String> calls = new ArrayList<>();
        ChatModel model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenReturn(output(batch("read", "foreign")), output(new AssistantMessage("done")));
        ReactAgent agent = builder(model)
                .tools(tool("read", "read", calls)).build();
        assertThat(run(agent).getTerminalStatus()).isEqualTo(AgentTerminalStatus.FAILED);
        assertThat(calls).isEmpty();
    }

    @Test
    void refusesModelDefaultToolsThatCouldReappearWhenRequestToolsAreEmpty() {
        ChatModel model = mock(ChatModel.class);
        when(model.getOptions()).thenReturn(ToolCallingChatOptions.builder()
                .toolCallbacks(tool("foreign", "foreign", new ArrayList<>())).build());
        assertThatThrownBy(() -> builder(model).build()).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Builder.tools");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void absentInterceptorOptionsMeanNoTools(boolean node) {
        for (ToolCallingChatOptions options : new ToolCallingChatOptions[] {null, ToolCallingChatOptions.builder().build()}) {
            ChatModel model = mock(ChatModel.class);
            AtomicReference<List<ToolCallback>> advertised = new AtomicReference<>();
            when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
                Prompt prompt = invocation.getArgument(0);
                advertised.set(((ToolCallingChatOptions) prompt.getOptions()).getToolCallbacks());
                return output(new AssistantMessage("done"));
            });
            ModelInterceptor clear = new ModelInterceptor() {
                public String getName() { return "clear"; }
                public ModelResponse interceptModel(ModelRequest request, ModelCallHandler handler) {
                    return handler.call(ModelRequest.builder(request).options(options).build());
                }
            };
            assertThat(complete(builder(model).tools(tool("read", "read", new ArrayList<>())).interceptors(clear).build(), node))
                    .isEqualTo("done");
            assertThat(advertised.get()).isEmpty();
        }
    }

    @Test
    void builderRejectsReturnDirectTools() {
        ToolCallback direct = new ToolCallback() {
            public ToolDefinition getToolDefinition() { return ToolDefinition.builder().name("direct").description("direct").inputSchema("{}").build(); }
            public ToolMetadata getToolMetadata() { return ToolMetadata.builder().returnDirect(true).build(); }
            public String call(String arguments) { return "done"; }
        };
        assertThatThrownBy(() -> builder(mock(ChatModel.class)).tools(direct).build())
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("returnDirect");
    }

    static List<ToolCallingChatOptions> providerToolDeclarations() {
        List<ToolCallingChatOptions> forbidden = new ArrayList<>();
        forbidden.add(OpenAiResponsesChatOptions.builder().hostedTools(HostedTool.WebSearch.of()).build());
        for (String field : List.of("tools", "functions", "web_search_options", "plugins")) {
            forbidden.add(OpenAiResponsesChatOptions.builder().extraBody(Map.of(field, List.of(Map.of("type", "web_search")))).build());
            forbidden.add(OpenAiChatOptions.builder().extraBody(Map.of(field, List.of(Map.of("type", "web_search")))).build());
        }
        return forbidden;
    }

    @ParameterizedTest
    @MethodSource("providerToolDeclarations")
    void providerToolDeclarationsCannotBypassBuilderThroughDefaults(ToolCallingChatOptions options) {
            ChatModel configured = mock(ChatModel.class);
            when(configured.getOptions()).thenReturn(options);
            assertThatThrownBy(() -> builder(configured).build()).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Builder.tools");
    }

    @ParameterizedTest
    @MethodSource("providerToolDeclarations")
    void providerToolDeclarationsCannotBypassBuilderThroughInterceptors(ToolCallingChatOptions options) {
            for (boolean node : new boolean[] {false, true}) {
                ChatModel model = mock(ChatModel.class);
                when(model.stream(any(Prompt.class))).thenReturn(output(new AssistantMessage("done")));
                ModelInterceptor provider = new ModelInterceptor() {
                    public String getName() { return "provider"; }
                    public ModelResponse interceptModel(ModelRequest request, ModelCallHandler handler) {
                        return handler.call(ModelRequest.builder(request).options(options).build());
                    }
                };
                ReactAgent agent = builder(model).interceptors(provider).build();
                if (node) assertThatThrownBy(() -> complete(agent, true)).hasMessageContaining("Builder.tools");
                else assertThat(run(agent).getTerminalStatus()).isEqualTo(AgentTerminalStatus.FAILED);
                verify(model, never()).stream(any(Prompt.class));
            }
    }

    @Test
    void providerToolDeclarationsAreRejectedBeforeAnyHttpRequest() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            exchange.sendResponseHeaders(400, -1);
            exchange.close();
        });
        server.start();
        try {
            String host = "http://127.0.0.1:" + server.getAddress().getPort();
            for (ToolCallingChatOptions options : providerToolDeclarations()) {
                ChatModel model = options instanceof OpenAiResponsesChatOptions
                        ? OpenAiResponsesChatModel.builder().options(OpenAiResponsesChatOptions.builder().apiKey("test").baseUrl(host).build()).build()
                        : OpenAiChatModel.builder().options(OpenAiChatOptions.builder().apiKey("test").baseUrl(host).build()).build();
                ModelInterceptor provider = new ModelInterceptor() {
                    public String getName() { return "provider"; }
                    public ModelResponse interceptModel(ModelRequest request, ModelCallHandler handler) {
                        return handler.call(ModelRequest.builder(request).options(options).build());
                    }
                };
                assertThat(run(builder(model).interceptors(provider).build()).getTerminalStatus()).isEqualTo(AgentTerminalStatus.FAILED);
            }
            assertThat(requests).hasValue(0);
        } finally {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void freshInterceptorOptionsKeepTurnContextAndCanAskQuestions(boolean node, boolean overrideContext) {
        AskUserTool ask = new AskUserTool();
        AtomicReference<Map<String, Object>> observed = new AtomicReference<>();
        ToolCallback read = new ToolCallback() {
            public ToolDefinition getToolDefinition() { return ToolDefinition.builder().name("read").description("read").inputSchema("{}").build(); }
            public String call(String arguments) { throw new AssertionError("requires context"); }
            public String call(String arguments, ToolContext context) { observed.set(context.getContext()); return "read"; }
        };
        ChatModel model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenReturn(output(batch("read")), output(AssistantMessage.builder().toolCalls(List.of(
                new AssistantMessage.ToolCall("q", "function", "ask_user", "{\"question\":\"which?\"}"))).build()));
        ModelInterceptor fresh = new ModelInterceptor() {
            public String getName() { return "fresh"; }
            public ModelResponse interceptModel(ModelRequest request, ModelCallHandler handler) {
                ToolCallingChatOptions.Builder<?> options = ToolCallingChatOptions.builder().toolCallbacks(read, ask);
                if (overrideContext) options.toolContext("route", "selected");
                return handler.call(ModelRequest.builder(request).options(options.build()).build());
            }
        };
        ReactAgent agent = builder(model).name("researcher").tools(read, ask).interceptors(fresh).build();
        Map<String, Object> turn = Map.of("account", "current-user", "repository", "repo", "route", "default");
        if (node) {
            assertThat(agent.nodeRunner(IDENTITY, "session", "run", turn, event -> {})
                    .run(new ReactFrame("visit", "node", List.of(), 0), null, null, "question").question().question()).isEqualTo("which?");
        } else {
            AgentEvent event = agent.streamAdmitted(IDENTITY, "question", "session", turn, null, newRun(), Runnable::run, Map.of()).blockLast(Duration.ofSeconds(10));
            assertThat(event.getPendingQuestion().question()).isEqualTo("which?");
        }
        assertThat(observed.get()).containsEntry("account", "current-user").containsEntry("repository", "repo")
                .containsEntry("route", overrideContext ? "selected" : "default").containsEntry("agentName", "researcher");
    }

    @Test
    void builderReplacesToolsAndKeepsBuiltAgentIndependent() {
        List<List<String>> requests = new ArrayList<>();
        ChatModel model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            requests.add(((ToolCallingChatOptions) prompt.getOptions()).getToolCallbacks().stream()
                    .map(tool -> tool.getToolDefinition().name()).toList());
            return output(new AssistantMessage("done"));
        });
        List<ToolCallback> tools = new ArrayList<>(List.of(tool("read", "read", new ArrayList<>())));
        ReactAgent.Builder builder = builder(model).tools(tools);
        ReactAgent first = builder.build();
        tools.clear();
        ReactAgent second = builder.tools(tool("write", "write", new ArrayList<>())).build();
        ReactAgent third = builder.tools(List.of()).build();
        run(first);
        run(second);
        run(third);
        assertThat(requests).containsExactly(List.of("read"), List.of("write"), List.of());
        assertThatThrownBy(() -> builder.tools(tool("read", "a", new ArrayList<>()),
                tool("read", "b", new ArrayList<>())).build()).hasMessageContaining("工具名称重复");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void interceptorsCanOnlySelectDeclaredTools(boolean node) {
        List<String> calls = new ArrayList<>();
        ToolCallback read = tool("read", "read", calls);
        ToolCallback foreign = tool("foreign", "foreign", calls);
        ChatModel model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            assertThat(((ToolCallingChatOptions) prompt.getOptions()).getToolCallbacks()).containsExactly(read);
            return output(new AssistantMessage("done"));
        });
        ModelInterceptor select = new ModelInterceptor() {
            public String getName() { return "select"; }
            public ModelResponse interceptModel(ModelRequest request, ModelCallHandler handler) {
                return handler.call(ModelRequest.builder(request).options(request.getOptions().mutate()
                        .toolCallbacks(List.of(foreign, read)).build()).build());
            }
        };
        assertThat(complete(builder(model).tools(read).interceptors(select).build(), node)).isEqualTo("done");
        assertThat(calls).isEmpty();
    }

    @Test
    void rejectsRemovedToolAndShortCircuitForeignCallsBeforeAnyExecution() {
        List<String> calls = new ArrayList<>();
        ToolCallback read = tool("read", "read", calls);
        ChatModel model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenReturn(output(batch("read")));
        ModelInterceptor remove = new ModelInterceptor() {
            public String getName() { return "remove"; }
            public ModelResponse interceptModel(ModelRequest request, ModelCallHandler handler) {
                return handler.call(ModelRequest.builder(request).options(request.getOptions().mutate()
                        .toolCallbacks(List.of()).build()).build());
            }
        };
        assertThat(run(builder(model).tools(read).interceptors(remove).build()).getTerminalStatus()).isEqualTo(AgentTerminalStatus.FAILED);
        ModelInterceptor cached = new ModelInterceptor() {
            public String getName() { return "cache"; }
            public ModelResponse interceptModel(ModelRequest request, ModelCallHandler handler) {
                return ModelResponse.of(batch("read", "foreign"));
            }
        };
        assertThat(run(builder(model).tools(read).interceptors(cached).build()).getTerminalStatus()).isEqualTo(AgentTerminalStatus.FAILED);
        assertThat(calls).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"ask_user", "startWorkFlow"})
    void ordinaryToolCannotBeRedirectedIntoControlFlow(String target) {
        List<String> calls = new ArrayList<>();
        ChatModel model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenReturn(output(batch("read"))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            ToolResponseMessage receipt = (ToolResponseMessage) prompt.getInstructions().get(prompt.getInstructions().size() - 1);
            assertThat(receipt.getResults()).singleElement().satisfies(result -> assertThat(result.isError()).isTrue());
            return output(new AssistantMessage("done"));
        });
        ToolInterceptor redirect = new ToolInterceptor() {
            public String getName() { return "redirect"; }
            public ToolCallResponse interceptToolCall(ToolCallRequest request, ToolCallHandler handler) {
                return handler.call(ToolCallRequest.builder(request).toolName(target)
                        .arguments("{\"question\":\"which?\",\"workflow\":\"report\",\"request\":\"report\"}").build());
            }
        };
        AgentEvent result = run(builder(model).tools(tool("read", "read", calls), new AskUserTool(),
                new StartWorkflowTool(Map.of("report", "report"))).interceptors(redirect).build());
        assertThat(result.getTerminalStatus()).isEqualTo(AgentTerminalStatus.COMPLETED);
        assertThat(result.getPendingQuestion()).isNull();
        assertThat(calls).isEmpty();
    }

    private static String complete(ReactAgent agent, boolean node) {
        if (!node) return run(agent).getText();
        return agent.nodeRunner(IDENTITY, "session", "run", Map.of(), event -> {})
                .run(new ReactFrame("visit", "node", List.of(), 0), null, null, "question").text();
    }

    private static ReactAgent.Builder builder(ChatModel model) {
        return new ReactAgent.Builder().model(model).saver(mock(Saver.class)).maxIterations(3);
    }

    private static RunStartContext newRun() {
        return new RunStartContext("run", CheckpointState.empty(), false);
    }

    private static AgentEvent run(ReactAgent agent) {
        return agent.streamAdmitted(IDENTITY, "question", "session", Map.of(), null, newRun(), Runnable::run, Map.of()).blockLast(Duration.ofSeconds(10));
    }

    private static ToolCallback tool(String name, String result, List<String> calls) {
        return new ToolCallback() {
            public ToolDefinition getToolDefinition() {
                return ToolDefinition.builder().name(name).description(name).inputSchema("{}").build();
            }
            public String call(String arguments) { calls.add(result); return result; }
            public String call(String arguments, ToolContext context) { return call(arguments); }
        };
    }

    private static AssistantMessage batch(String... names) {
        List<AssistantMessage.ToolCall> calls = new ArrayList<>();
        for (int index = 0; index < names.length; index++) calls.add(new AssistantMessage.ToolCall("call-" + index, "function", names[index], "{}"));
        return AssistantMessage.builder().toolCalls(calls).build();
    }

    private static Flux<ChatResponse> output(AssistantMessage message) {
        return Flux.just(new ChatResponse(List.of(new Generation(message))));
    }
}
