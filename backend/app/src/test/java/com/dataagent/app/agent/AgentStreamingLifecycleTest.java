package com.dataagent.app.agent;

import com.dataagent.model.persistence.CheckpointState;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.AgentEventTypeEnum;
import com.dataagent.model.agent.AgentTerminalStatus;
import com.dataagent.runtime.hook.Hook;
import com.dataagent.runtime.hook.ModelHook;
import com.dataagent.runtime.agent.ModelRequest;
import com.dataagent.runtime.agent.OverAllState;
import com.dataagent.runtime.agent.ReactAgent;
import com.dataagent.runtime.agent.RunnableConfig;
import com.dataagent.runtime.interceptor.StreamingModelInterceptor;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;

import com.dataagent.model.persistence.RunStartContext;
import com.dataagent.runtime.persistence.Saver;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.reactivestreams.Subscription;
import reactor.core.Disposable;
import reactor.core.publisher.BaseSubscriber;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AgentStreamingLifecycleTest {
    private static final AccountIdentity IDENTITY = new AccountIdentity(java.util.UUID.randomUUID());
    @Test
    void runsStreamingCallbacksBetweenBeforeAndAfterModelWithFinalCallbackContext() {
        List<String> calls = new ArrayList<>();
        ModelHook hook = new ModelHook() {
            public String getName() { return "state"; }
            public CompletableFuture<Map<String, Object>> beforeModel(OverAllState state, RunnableConfig config) {
                calls.add("beforeModel");
                return CompletableFuture.completedFuture(Map.of("business", "approved"));
            }
            public CompletableFuture<Map<String, Object>> afterModel(OverAllState state, RunnableConfig config) {
                calls.add("afterModel:" + state.messages().get(state.messages().size() - 1).getText());
                return CompletableFuture.completedFuture(Map.of());
            }
        };
        StreamingModelInterceptor interceptor = new StreamingModelInterceptor() {
            public ModelRequest beforeStreamCall(ModelRequest request) {
                calls.add("beforeStream:" + request.getContext().get("business"));
                return ModelRequest.builder(request).systemMessage(new SystemMessage("callback-only"))
                        .context(Map.of("marker", "threaded")).build();
            }
            public ChatResponse onStreamChunk(ChatResponse chunk, ModelRequest request) {
                String text = chunk.getResult().getOutput().getText();
                calls.add("chunk:" + request.getContext().get("marker") + ":" + text);
                return text.equals("drop") ? null : response(text.toUpperCase());
            }
            public void afterStreamComplete(AssistantMessage output, ModelRequest request) {
                calls.add("complete:" + output.getText() + ":" + request.getContext().get("marker"));
            }
        };
        ChatModel model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            calls.add("model");
            return Flux.just(response("a"), response("drop"), response("b"));
        });
        List<AgentEvent> events = new ReactAgent.Builder().model(model).saver(mock(Saver.class)).systemPrompt("actual")
                .hooks(hook).streamingInterceptors(interceptor).build()
                .streamAdmitted(IDENTITY, "question", "session", Map.of(), null, newRun(), Runnable::run, Map.of())
                .collectList().block(Duration.ofSeconds(10));
        assertThat(events.get(events.size() - 1).getTerminalStatus()).isEqualTo(AgentTerminalStatus.COMPLETED);
        assertThat(calls).containsExactly("beforeModel", "beforeStream:approved", "model",
                "chunk:threaded:a", "chunk:threaded:drop", "chunk:threaded:b", "complete:AB:threaded", "afterModel:AB");
        assertThat(events).filteredOn(event -> event.getType() == AgentEventTypeEnum.TEXT_DELTA)
                .extracting(AgentEvent::getText).containsExactly("A", "B");
        ArgumentCaptor<Prompt> prompt = ArgumentCaptor.forClass(Prompt.class);
        verify(model).stream(prompt.capture());
        assertThat(prompt.getValue().getSystemMessage().getText()).isEqualTo("actual");
    }

    @Test
    void filtersTheWholeReplyBeforePublishingAnyTextAndPersistsOnlyFilteredOutput() {
        ChatModel model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(response("sec"), response("ret")));
        Saver saver = mock(Saver.class);
        List<AgentEvent> events = new ReactAgent.Builder().model(model).saver(saver).hooks(redaction()).build()
                .streamAdmitted(IDENTITY, "question", "session", Map.of(), null, newRun(), Runnable::run, Map.of()).collectList().block(Duration.ofSeconds(10));
        assertThat(events).filteredOn(event -> event.getType() == AgentEventTypeEnum.TEXT_DELTA)
                .extracting(AgentEvent::getText).containsExactly("[redacted]");
        ArgumentCaptor<AssistantMessage> saved = ArgumentCaptor.forClass(AssistantMessage.class);
        verify(saver).finishCompleted(eq(IDENTITY), eq("run"), anyInt(), anyInt(), any(), saved.capture());
        assertThat(saved.getValue().getText()).isEqualTo("[redacted]");
    }

    @Test
    void failedBufferedStreamDoesNotPublishUnfilteredPartialText() {
        ChatModel model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenReturn(Flux.concat(Flux.just(response("secret")),
                Flux.error(new IllegalStateException("stream failed"))));
        List<String> callbacks = new ArrayList<>();
        StreamingModelInterceptor interceptor = new StreamingModelInterceptor() {
            public void afterStreamComplete(AssistantMessage output, ModelRequest request) { callbacks.add("complete"); }
            public void onStreamError(Throwable error, ModelRequest request) { callbacks.add(error.getMessage()); }
        };
        List<AgentEvent> events = new ReactAgent.Builder().model(model).saver(mock(Saver.class)).hooks(redaction())
                .streamingInterceptors(interceptor).build()
                .streamAdmitted(IDENTITY, "question", "session", Map.of(), null, newRun(), Runnable::run, Map.of())
                .collectList().block(Duration.ofSeconds(10));
        assertThat(callbacks).containsExactly("stream failed");
        assertThat(events).noneMatch(event -> event.getType() == AgentEventTypeEnum.TEXT_DELTA);
        assertThat(events.get(events.size() - 1).getTerminalStatus()).isEqualTo(AgentTerminalStatus.FAILED);
    }

    @Test
    void completesRunWhenClientLeavesBeforeReadingAnyEvents() {
        ChatModel model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(response("完整回答")));
        Saver saver = mock(Saver.class);
        new ReactAgent.Builder().model(model).saver(saver).build()
                .streamAdmitted(IDENTITY, "question", "session", Map.of(), null, newRun(), Runnable::run, Map.of())
                .subscribe(new BaseSubscriber<AgentEvent>() {
                    @Override
                    protected void hookOnSubscribe(Subscription subscription) {
                        cancel();
                    }
                });
        verify(saver, timeout(5000)).finishCompleted(same(IDENTITY), eq("run"), anyInt(), anyInt(), any(), any());
        verify(saver, never()).finishIncomplete(any(), any(), any(), any(), anyInt(), anyInt(), any());
    }

    @Test
    void disconnectDoesNotCancelAnActiveModelOrPreventSavingItsAnswer() throws InterruptedException {
        ChatModel model = mock(ChatModel.class);
        Saver saver = mock(Saver.class);
        CountDownLatch subscribed = new CountDownLatch(1);
        Sinks.One<ChatResponse> output = Sinks.one();
        when(model.stream(any(Prompt.class))).thenReturn(output.asMono().flux().doOnSubscribe(ignored -> subscribed.countDown()));
        Disposable stream = new ReactAgent.Builder().model(model).saver(saver).build()
                .streamAdmitted(IDENTITY, "question", "session", Map.of(), null, newRun(), Runnable::run, Map.of()).subscribe();
        try {
            assertThat(subscribed.await(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            stream.dispose();
            output.tryEmitValue(response("late"));
        }
        ArgumentCaptor<AssistantMessage> saved = ArgumentCaptor.forClass(AssistantMessage.class);
        verify(saver, timeout(5000)).finishCompleted(same(IDENTITY), eq("run"), anyInt(), anyInt(), any(), saved.capture());
        assertThat(saved.getValue().getText()).isEqualTo("late");
        verify(saver, never()).finishIncomplete(any(), any(), any(), any(), anyInt(), anyInt(), any());
    }

    private static Hook redaction() {
        return new ModelHook() {
            public String getName() { return "redaction"; }
            public List<UnaryOperator<AssistantMessage>> getStreamingOutputFilters() {
                return List.of(message -> new AssistantMessage(message.getText().replace("secret", "[redacted]")));
            }
        };
    }

    private static ChatResponse response(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }

    private static RunStartContext newRun() {
        return new RunStartContext("run", CheckpointState.empty(), false);
    }
}
