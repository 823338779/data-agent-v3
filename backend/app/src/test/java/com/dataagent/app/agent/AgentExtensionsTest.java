package com.dataagent.app.agent;

import com.dataagent.model.persistence.CheckpointState;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.AgentEventTypeEnum;
import com.dataagent.model.agent.AgentTerminalStatus;
import com.dataagent.runtime.hook.AgentHook;
import com.dataagent.runtime.agent.ModelCallHandler;
import com.dataagent.runtime.hook.ModelHook;
import com.dataagent.runtime.interceptor.ModelInterceptor;
import com.dataagent.runtime.agent.ModelRequest;
import com.dataagent.runtime.agent.ModelResponse;
import com.dataagent.runtime.agent.OverAllState;
import com.dataagent.runtime.agent.ReactAgent;
import com.dataagent.runtime.agent.RunnableConfig;
import com.dataagent.runtime.hook.SummarizationHook;
import com.dataagent.runtime.interceptor.ToolCallHandler;
import com.dataagent.runtime.toolexecutor.ToolCallRequest;
import com.dataagent.runtime.toolexecutor.ToolCallResponse;
import com.dataagent.runtime.interceptor.ToolInterceptor;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.dataagent.runtime.persistence.Saver;
import com.dataagent.model.persistence.RunStartContext;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
import reactor.core.publisher.Flux;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AgentExtensionsTest {
    private static final AccountIdentity IDENTITY = new AccountIdentity(java.util.UUID.randomUUID());
    @Test
    void invokesOrderedLifecyclesAndPersistsAfterHookUpdates() {
        List<String> calls = new ArrayList<>();
        Saver saver = mock(Saver.class);
        ChatModel model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            calls.add("model");
            return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("answer")))));
        });
        AgentHook outer = agentHook("a", 0, calls);
        AgentHook inner = agentHook("b", 1, calls);
        ModelHook modelOuter = modelHook("a", 0, calls);
        ModelHook modelInner = modelHook("b", 1, calls);
        List<AgentEvent> events = new ReactAgent.Builder().saver(saver).model(model)
                .hooks(inner, modelInner, outer, modelOuter).build()
                .streamAdmitted(IDENTITY, "question", "session", Map.of(), null, newRun(), Runnable::run, Map.of())
                .collectList().block(Duration.ofSeconds(10));
        assertThat(events.get(events.size() - 1).getTerminalStatus()).isEqualTo(AgentTerminalStatus.COMPLETED);
        assertThat(calls).containsExactly("a.beforeAgent", "b.beforeAgent", "a.beforeModel", "b.beforeModel",
                "model", "b.afterModel", "a.afterModel", "b.afterAgent", "a.afterAgent");
        ArgumentCaptor<CheckpointState> saved = ArgumentCaptor.forClass(CheckpointState.class);
        verify(saver).finishCompleted(eq(IDENTITY), eq("run"), anyInt(), eq(1), saved.capture(), any());
        assertThat(saved.getValue().businessData()).containsEntry("a.afterAgent", true).containsEntry("b.afterModel", true);
    }

    @Test
    void modelHookCanOverrideJustBeforeModel() {
        List<String> calls = new ArrayList<>();
        ModelHook hook = new ModelHook() {
            @Override
            public String getName() { return "selected"; }

            @Override
            public CompletableFuture<Map<String, Object>> beforeModel(OverAllState state, RunnableConfig config) {
                calls.add("selected.beforeModel");
                return CompletableFuture.completedFuture(Map.of());
            }
        };
        ChatModel model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenReturn(
                Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("answer"))))));

        AgentEvent last = new ReactAgent.Builder().saver(mock(Saver.class)).model(model).hooks(hook)
                .build()
                .streamAdmitted(IDENTITY, "question", "session", Map.of(), null, newRun(), Runnable::run, Map.of()).blockLast(Duration.ofSeconds(10));

        assertThat(last.getTerminalStatus()).isEqualTo(AgentTerminalStatus.COMPLETED);
        assertThat(calls).containsExactly("selected.beforeModel");
    }

    @Test
    void shortCircuitResponseUsesTheSameStreamingAndPersistencePath() {
        Saver saver = mock(Saver.class);
        ChatModel model = mock(ChatModel.class);
        ModelInterceptor cached = new ModelInterceptor() {
            public String getName() { return "cached"; }
            public ModelResponse interceptModel(ModelRequest request, ModelCallHandler handler) {
                return ModelResponse.of(new AssistantMessage("cached answer"));
            }
        };
        List<AgentEvent> events = new ReactAgent.Builder().saver(saver).model(model).interceptors(cached)
                .build()
                .streamAdmitted(IDENTITY, "question", "session", Map.of(), null, newRun(), Runnable::run, Map.of()).collectList().block(Duration.ofSeconds(10));
        verify(model, never()).stream(any(Prompt.class));
        assertThat(events).filteredOn(e -> e.getType() == AgentEventTypeEnum.TEXT_DELTA)
                .extracting(AgentEvent::getText).containsExactly("cached answer");
        assertThat(events.get(events.size() - 1).getTerminalStatus()).isEqualTo(AgentTerminalStatus.COMPLETED);
        verify(saver).finishCompleted(eq(IDENTITY), eq("run"), anyInt(), eq(1), any(),
                org.mockito.ArgumentMatchers.argThat(message -> message.getText().equals("cached answer")));
    }

    @Test
    void wrapsToolRetriesBeforeOneReceiptAndRunsModelHooksForEveryRound() {
        Saver saver = mock(Saver.class);
        ChatModel model = mock(ChatModel.class);
        AssistantMessage request = AssistantMessage.builder().toolCalls(List.of(
                new AssistantMessage.ToolCall("call", "function", "lookup", "original"))).build();
        when(model.stream(any(Prompt.class))).thenReturn(
                Flux.just(new ChatResponse(List.of(new Generation(request)))),
                Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("done"))))));
        ToolCallback tool = mock(ToolCallback.class);
        when(tool.getToolDefinition()).thenReturn(ToolDefinition.builder().name("lookup")
                .description("lookup").inputSchema("{}").build());
        when(tool.getToolMetadata()).thenReturn(ToolMetadata.builder().build());
        when(tool.call(eq("rewritten"), any(ToolContext.class)))
                .thenThrow(new IllegalStateException("retry me")).thenReturn("value".repeat(100));
        ToolInterceptor retry = new ToolInterceptor() {
            public String getName() { return "retry"; }
            public ToolCallResponse interceptToolCall(ToolCallRequest input, ToolCallHandler handler) {
                ToolCallRequest rewritten = ToolCallRequest.builder(input).arguments("rewritten").build();
                ToolCallResponse response = handler.call(rewritten);
                if (response.isError()) response = handler.call(rewritten);
                return ToolCallResponse.of("different-id", "different-name", "wrapped " + response.getResult());
            }
        };
        AtomicInteger before = new AtomicInteger();
        AtomicInteger after = new AtomicInteger();
        AtomicReference<List<Message>> beforeSummary = new AtomicReference<>();
        ModelHook rounds = new ModelHook() {
            public String getName() { return "rounds"; }
            public List<ToolInterceptor> getToolInterceptors() { return List.of(retry); }
            public CompletableFuture<Map<String, Object>> beforeModel(OverAllState state, RunnableConfig config) {
                if (before.incrementAndGet() == 2) {
                    beforeSummary.set(state.messages());
                }
                return CompletableFuture.completedFuture(Map.of());
            }
            public CompletableFuture<Map<String, Object>> afterModel(OverAllState state, RunnableConfig config) {
                after.incrementAndGet();
                return CompletableFuture.completedFuture(Map.of("lastRound", after.get(),
                        MESSAGES, new SystemMessage("next round instruction")));
            }
        };
        ChatModel summaryModel = mock(ChatModel.class);
        when(summaryModel.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of(
                new Generation(new AssistantMessage("{\"lookup\":\"value\"}")))));
        List<AgentEvent> events = new ReactAgent.Builder().saver(saver).model(model)
                .hooks(rounds, new SummarizationHook(summaryModel, 1, 1))
                .tools(List.of(tool))
                .build()
                .streamAdmitted(IDENTITY, "question", "session", Map.of(), null, newRun(), Runnable::run, Map.of()).collectList().block(Duration.ofSeconds(10));
        assertThat(events.get(events.size() - 1).getTerminalStatus()).isEqualTo(AgentTerminalStatus.COMPLETED);
        assertThat(before.get()).isEqualTo(2);
        assertThat(after.get()).isEqualTo(2);
        List<Message> messages = beforeSummary.get();
        Message toolRequest = messages.stream().filter(message ->
                message instanceof AssistantMessage assistant && assistant.hasToolCalls()).findFirst().orElseThrow();
        assertThat(messages.get(messages.indexOf(toolRequest) + 1)).isInstanceOf(ToolResponseMessage.class);
        verify(tool, times(2)).call(eq("rewritten"), any(ToolContext.class));
        verify(saver).appendToolResult(eq(IDENTITY), eq("run"), eq(2), eq(1), eq(1), argThat(receipt ->
                receipt.id().equals("call") && receipt.name().equals("lookup") && !receipt.isError()), anyLong());
        assertThat(events).filteredOn(e -> e.getType() == AgentEventTypeEnum.TOOL_COMPLETED)
                .extracting(e -> e.getToolCall().getResult()).containsExactly("wrapped " + "value".repeat(100));
        verify(summaryModel).call(any(Prompt.class));
        ArgumentCaptor<Prompt> prompts = ArgumentCaptor.forClass(Prompt.class);
        verify(model, times(2)).stream(prompts.capture());
        assertThat(prompts.getAllValues().get(1).getInstructions()).noneMatch(message ->
                message instanceof ToolResponseMessage || message instanceof AssistantMessage assistant && assistant.hasToolCalls());
    }

    @Test
    void emitsOnlyTheStreamTransformedByTheInterceptor() {
        ChatModel model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(
                new ChatResponse(List.of(new Generation(new AssistantMessage("raw"))))));
        ModelInterceptor transform = new ModelInterceptor() {
            public String getName() { return "transform"; }
            public ModelResponse interceptModel(ModelRequest request, ModelCallHandler handler) {
                @SuppressWarnings("unchecked")
                Flux<ChatResponse> stream = (Flux<ChatResponse>) handler.call(request).getMessage();
                return ModelResponse.of(stream.map(chunk -> new ChatResponse(List.of(
                        new Generation(new AssistantMessage("visible"))))));
            }
        };
        Saver saver = mock(Saver.class);
        List<AgentEvent> events = new ReactAgent.Builder().saver(saver).model(model).interceptors(transform)
                .build()
                .streamAdmitted(IDENTITY, "question", "session", Map.of(), null, newRun(), Runnable::run, Map.of()).collectList().block(Duration.ofSeconds(10));
        assertThat(events).filteredOn(e -> e.getType() == AgentEventTypeEnum.TEXT_DELTA)
                .extracting(AgentEvent::getText).containsExactly("visible");
        verify(saver).finishCompleted(eq(IDENTITY), eq("run"), anyInt(), eq(1), any(), argThat(reply -> reply.getText().equals("visible")));
    }

    @Test
    void afterHooksCanAppendInstructionsWithoutReplacingTheAssistantAnswer() {
        ChatModel model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(new ChatResponse(List.of(
                new Generation(new AssistantMessage("answer"))))));
        ModelHook instructions = new ModelHook() {
            public String getName() { return "instructions"; }
            public CompletableFuture<Map<String, Object>> afterModel(OverAllState state, RunnableConfig config) {
                return CompletableFuture.completedFuture(Map.of(MESSAGES, new SystemMessage("next round rule")));
            }
        };
        AgentHook finalState = new AgentHook() {
            public String getName() { return "final_state"; }
            public CompletableFuture<Map<String, Object>> afterAgent(OverAllState state, RunnableConfig config) {
                return CompletableFuture.completedFuture(Map.of(MESSAGES, new SystemMessage("next run rule")));
            }
        };
        Saver saver = mock(Saver.class);
        List<AgentEvent> events = new ReactAgent.Builder().saver(saver).model(model).hooks(instructions, finalState)
                .build()
                .streamAdmitted(IDENTITY, "question", "session", Map.of(), null, newRun(), Runnable::run, Map.of()).collectList().block(Duration.ofSeconds(10));
        assertThat(events.get(events.size() - 1).getTerminalStatus()).isEqualTo(AgentTerminalStatus.COMPLETED);
        verify(saver).finishCompleted(eq(IDENTITY), eq("run"), anyInt(), eq(1), any(), argThat(reply -> reply.getText().equals("answer")));
    }

    private static RunStartContext newRun() {
        return new RunStartContext("run", CheckpointState.empty(), false);
    }

    private static AgentHook agentHook(String name, int order, List<String> calls) {
        return new AgentHook() {
            public String getName() { return name; }
            public int getOrder() { return order; }
            public CompletableFuture<Map<String, Object>> beforeAgent(OverAllState state, RunnableConfig config) {
                calls.add(name + ".beforeAgent");
                return CompletableFuture.completedFuture(Map.of());
            }
            public CompletableFuture<Map<String, Object>> afterAgent(OverAllState state, RunnableConfig config) {
                calls.add(name + ".afterAgent");
                return CompletableFuture.completedFuture(Map.of(name + ".afterAgent", true));
            }
        };
    }

    private static ModelHook modelHook(String name, int order, List<String> calls) {
        return new ModelHook() {
            public String getName() { return name; }
            public int getOrder() { return order; }
            public CompletableFuture<Map<String, Object>> beforeModel(OverAllState state, RunnableConfig config) {
                calls.add(name + ".beforeModel");
                return CompletableFuture.completedFuture(Map.of());
            }
            public CompletableFuture<Map<String, Object>> afterModel(OverAllState state, RunnableConfig config) {
                assertThat(state.messages().get(state.messages().size() - 1)).isInstanceOf(AssistantMessage.class);
                calls.add(name + ".afterModel");
                return CompletableFuture.completedFuture(Map.of(name + ".afterModel", true));
            }
        };
    }
}
