package com.dataagent.app.agent;

import com.dataagent.model.persistence.CheckpointState;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.AgentTerminalStatus;
import com.dataagent.runtime.hook.AgentHook;
import com.dataagent.runtime.hook.Hook;
import com.dataagent.runtime.agent.ModelCallHandler;
import com.dataagent.runtime.hook.ModelHook;
import com.dataagent.runtime.interceptor.ModelInterceptor;
import com.dataagent.runtime.agent.ModelRequest;
import com.dataagent.runtime.agent.ModelResponse;
import com.dataagent.runtime.agent.ReactAgent;
import com.dataagent.runtime.interceptor.ToolCallHandler;
import com.dataagent.runtime.toolexecutor.ToolCallRequest;
import com.dataagent.runtime.toolexecutor.ToolCallResponse;
import com.dataagent.runtime.interceptor.ToolInterceptor;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import com.dataagent.model.persistence.RunStartContext;
import com.dataagent.runtime.persistence.Saver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AgentInterceptorParityTest {
    private static final AccountIdentity IDENTITY = new AccountIdentity(java.util.UUID.randomUUID());

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void racingRequestsUseTheAcceptedResponsesScope(boolean fabricated) {
        ToolCallback primary = tool("primary", "primary");
        ToolCallback fallback = tool("fallback", "fallback");
        Sinks.One<ChatResponse> winner = Sinks.one();
        ChatModel model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            if (prompt.getInstructions().stream().anyMatch(ToolResponseMessage.class::isInstance)) return answer();
            String route = (String) ((ToolCallingChatOptions) prompt.getOptions()).getToolContext().get("route");
            if (route.equals("primary")) return winner.asMono().flux();
            return Flux.defer(() -> {
                winner.tryEmitValue(toolCall(fabricated ? "fallback" : "primary").blockFirst());
                return Flux.never();
            });
        });
        ModelInterceptor racing = new ModelInterceptor() {
            public String getName() { return "race"; }
            public ModelResponse interceptModel(ModelRequest request, ModelCallHandler handler) {
                ModelRequest first = ModelRequest.builder(request).options(request.getOptions().mutate()
                        .toolCallbacks(List.of(primary)).toolContext("route", "primary").build()).build();
                ModelRequest second = ModelRequest.builder(request).options(request.getOptions().mutate()
                        .toolCallbacks(List.of(fallback)).toolContext("route", "fallback").build()).build();
                return ModelResponse.of(Flux.firstWithSignal(stream(handler.call(first)), stream(handler.call(second))));
            }
        };
        AgentEvent last = new ReactAgent.Builder().model(model).saver(mock(Saver.class)).interceptors(racing).tools(primary, fallback).build()
                .streamAdmitted(IDENTITY, "question", "session", Map.of(), null, newRun(), Runnable::run, Map.of()).blockLast(Duration.ofSeconds(10));
        assertThat(last.getTerminalStatus()).isEqualTo(fabricated ? AgentTerminalStatus.FAILED : AgentTerminalStatus.COMPLETED);
        verify(primary, times(fabricated ? 0 : 1)).call(anyString(), any(ToolContext.class));
        verify(fallback, times(0)).call(anyString(), any(ToolContext.class));
    }

    @Test
    void mixedResponsesWithDifferentToolContextsFailBeforeExecution() {
        ToolCallback lookup = tool("lookup", "lookup");
        ChatModel model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            if (prompt.getInstructions().stream().anyMatch(ToolResponseMessage.class::isInstance)) return answer();
            String route = (String) ((ToolCallingChatOptions) prompt.getOptions()).getToolContext().get("route");
            return route.equals("first") ? toolCall() : answer();
        });
        ModelInterceptor merge = new ModelInterceptor() {
            public String getName() { return "merge"; }
            public ModelResponse interceptModel(ModelRequest request, ModelCallHandler handler) {
                ModelRequest first = ModelRequest.builder(request).options(request.getOptions().mutate().toolContext("route", "first").build()).build();
                ModelRequest second = ModelRequest.builder(request).options(request.getOptions().mutate().toolContext("route", "second").build()).build();
                return ModelResponse.of(Flux.concat(stream(handler.call(first)), stream(handler.call(second))));
            }
        };
        AgentEvent result = new ReactAgent.Builder().model(model).saver(mock(Saver.class)).interceptors(merge).tools(lookup).build()
                .streamAdmitted(IDENTITY, "question", "session", Map.of(), null, newRun(), Runnable::run, Map.of()).blockLast(Duration.ofSeconds(10));
        assertThat(result.getTerminalStatus()).isEqualTo(AgentTerminalStatus.FAILED);
        verify(lookup, times(0)).call(anyString(), any(ToolContext.class));
    }
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void executesToolsFromTheSubscribedRequestInsteadOfTheLastConstructedFallback(boolean primaryFails) {
        ToolCallback primary = tool("primary", "primary");
        ToolCallback fallback = tool("fallback", "fallback");
        ChatModel model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            if (prompt.getInstructions().stream().anyMatch(ToolResponseMessage.class::isInstance)) return answer();
            String route = (String) ((ToolCallingChatOptions) prompt.getOptions()).getToolContext().get("route");
            return primaryFails && route.equals("primary") ? Flux.error(new IllegalStateException("primary failed")) : toolCall(route);
        });
        ModelInterceptor routing = new ModelInterceptor() {
            public String getName() { return "fallback"; }
            public ModelResponse interceptModel(ModelRequest request, ModelCallHandler handler) {
                ModelRequest first = ModelRequest.builder(request).options(request.getOptions().mutate()
                        .toolCallbacks(List.of(primary)).toolContext("route", "primary").build()).build();
                ModelRequest second = ModelRequest.builder(request).options(request.getOptions().mutate()
                        .toolCallbacks(List.of(fallback)).toolContext("route", "fallback").build()).build();
                Flux<ChatResponse> primaryStream = stream(handler.call(first));
                Flux<ChatResponse> fallbackStream = stream(handler.call(second));
                return ModelResponse.of(primaryStream.onErrorResume(error -> fallbackStream));
            }
        };
        List<AgentEvent> events = new ReactAgent.Builder().model(model).saver(mock(Saver.class)).interceptors(routing)
                .tools(List.of(primary, fallback))
                .build()
                .streamAdmitted(IDENTITY, "question", "session", Map.of(), null, newRun(), Runnable::run, Map.of()).collectList().block(Duration.ofSeconds(10));
        assertThat(events.get(events.size() - 1).getTerminalStatus()).isEqualTo(AgentTerminalStatus.COMPLETED);
        verify(primary, times(primaryFails ? 0 : 1)).call(anyString(), any(ToolContext.class));
        verify(fallback, times(primaryFails ? 1 : 0)).call(anyString(), any(ToolContext.class));
        ArgumentCaptor<ToolContext> context = ArgumentCaptor.forClass(ToolContext.class);
        verify(primaryFails ? fallback : primary).call(eq("{}"), context.capture());
        assertThat(context.getValue().getContext()).containsEntry("route", primaryFails ? "fallback" : "primary");
    }

    @Test
    void explicitNamesOverrideHookInterceptorsWithinEachKind() {
        List<String> calls = new ArrayList<>();
        ModelInterceptor explicitModel = modelInterceptor("shared", "explicit-model", calls);
        ToolInterceptor explicitTool = toolInterceptor("shared", "explicit-tool", calls);
        Hook contributed = new ModelHook() {
            public String getName() { return "contributed"; }
            public List<ModelInterceptor> getModelInterceptors() {
                return List.of(modelInterceptor("shared", "duplicate-model", calls),
                        modelInterceptor("hook-only", "hook-model", calls));
            }
            public List<ToolInterceptor> getToolInterceptors() {
                return List.of(toolInterceptor("shared", "duplicate-tool", calls),
                        toolInterceptor("hook-only", "hook-tool", calls));
            }
        };
        Hook duplicateHook = new AgentHook() {
            public String getName() { return "second"; }
            public List<ModelInterceptor> getModelInterceptors() {
                return List.of(modelInterceptor("hook-only", "second-model", calls));
            }
            public List<ToolInterceptor> getToolInterceptors() {
                return List.of(toolInterceptor("hook-only", "second-tool", calls));
            }
        };
        ChatModel model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenReturn(toolCall(), answer());
        List<AgentEvent> events = new ReactAgent.Builder().saver(mock(Saver.class)).model(model)
                .hooks(contributed, duplicateHook).interceptors(explicitModel, explicitTool)
                .tools(List.of(tool("result")))
                .build()
                .streamAdmitted(IDENTITY, "question", "session", Map.of(), null, newRun(), Runnable::run, Map.of()).collectList().block(Duration.ofSeconds(10));
        assertThat(events.get(events.size() - 1).getTerminalStatus()).isEqualTo(AgentTerminalStatus.COMPLETED);
        assertThat(calls).containsExactly("explicit-model", "hook-model", "explicit-tool", "hook-tool",
                "explicit-model", "hook-model");
    }

    @Test
    void modelContextContainsHookStateWithMetadataPrecedenceButDoesNotWriteRequestChangesBack() {
        Saver saver = mock(Saver.class);
        AtomicReference<Map<String, Object>> received = new AtomicReference<>();
        ModelHook stateHook = TestHooks.beforeModel((state, config) -> CompletableFuture.completedFuture(
                Map.of("business", "approved", "runId", "state-run")));
        ModelInterceptor interceptor = new ModelInterceptor() {
            public String getName() { return "state_reader"; }
            public ModelResponse interceptModel(ModelRequest request, ModelCallHandler handler) {
                received.set(Map.copyOf(request.getContext()));
                request.getContext().put("business", "request-only");
                return handler.call(request);
            }
        };
        ChatModel model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenReturn(answer());
        new ReactAgent.Builder().model(model).saver(saver).hooks(stateHook).interceptors(interceptor).build()
                .streamAdmitted(IDENTITY, "question", "session", Map.of("tool-only", "configured"), null, newRun(), Runnable::run, Map.of()).blockLast(Duration.ofSeconds(10));
        assertThat(received.get()).containsEntry("business", "approved").containsEntry("runId", "run")
                .containsEntry("sessionId", "session").containsKey("messages").doesNotContainKey("tool-only");
        ArgumentCaptor<CheckpointState> state = ArgumentCaptor.forClass(CheckpointState.class);
        verify(saver).finishCompleted(eq(IDENTITY), eq("run"), anyInt(), anyInt(), state.capture(), any());
        assertThat(state.getValue().businessData()).containsEntry("business", "approved");
    }

    private static ModelInterceptor modelInterceptor(String name, String marker, List<String> calls) {
        return new ModelInterceptor() {
            public String getName() { return name; }
            public ModelResponse interceptModel(ModelRequest request, ModelCallHandler handler) {
                calls.add(marker);
                return handler.call(request);
            }
        };
    }

    private static ToolInterceptor toolInterceptor(String name, String marker, List<String> calls) {
        return new ToolInterceptor() {
            public String getName() { return name; }
            public ToolCallResponse interceptToolCall(ToolCallRequest request, ToolCallHandler handler) {
                calls.add(marker);
                return handler.call(request);
            }
        };
    }

    private static ToolCallback tool(String result) { return tool("lookup", result); }

    private static ToolCallback tool(String name, String result) {
        ToolCallback tool = mock(ToolCallback.class);
        when(tool.getToolDefinition()).thenReturn(ToolDefinition.builder().name(name).description(name)
                .inputSchema("{}").build());
        when(tool.getToolMetadata()).thenReturn(ToolMetadata.builder().build());
        when(tool.call(anyString(), any(ToolContext.class))).thenReturn(result);
        return tool;
    }

    private static RunStartContext newRun() {
        return new RunStartContext("run", CheckpointState.empty(), false);
    }

    private static Flux<ChatResponse> answer() {
        return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("answer")))));
    }

    private static Flux<ChatResponse> toolCall() { return toolCall("lookup"); }

    private static Flux<ChatResponse> toolCall(String name) {
        return Flux.just(new ChatResponse(List.of(new Generation(AssistantMessage.builder().toolCalls(List.of(
                new AssistantMessage.ToolCall("call", "function", name, "{}"))).build()))));
    }

    @SuppressWarnings("unchecked")
    private static Flux<ChatResponse> stream(ModelResponse response) {
        return (Flux<ChatResponse>) response.getMessage();
    }
}
