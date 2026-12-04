package com.metricplatform.runtimeimpl.agent;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import com.metricplatform.runtimeimpl.persistence.ConversationStore.Status;
import com.metricplatform.runtimeimpl.persistence.MemorySaver;
import org.junit.jupiter.api.Test;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.part.StreamingParts;
import org.springframework.ai.chat.messages.part.ToolCallPart;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.FinishReasonCategory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.function.FunctionToolCallback;

import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

class ReactAgentStreamingTest {

    @Test
    void sendsTextDeltasBeforeTheUpstreamModelCompletes() throws Exception {
        AtomicReference<FluxSink<ChatResponse>> upstream = new AtomicReference<>();
        CountDownLatch subscribed = new CountDownLatch(1);
        CountDownLatch deltaReceived = new CountDownLatch(1);
        CountDownLatch completed = new CountDownLatch(1);
        List<AgentEvent> events = new CopyOnWriteArrayList<>();
        ChatModel model = model(prompt -> Flux.create(sink -> {
            upstream.set(sink);
            subscribed.countDown();
        }));
        ReactAgent agent = ReactAgent.builder().saver(new MemorySaver()).model(model).build();
        Disposable subscription = agent.stream("你好", "stream-thread").subscribe(event -> {
            events.add(event);
            if (event.type() == AgentEventTypeEnum.TEXT_DELTA) {
                deltaReceived.countDown();
            }
        }, failure -> completed.countDown(), completed::countDown);
        try {
            assertThat(subscribed.await(5, TimeUnit.SECONDS)).isTrue();
            upstream.get().next(response(new AssistantMessage("你")));
            assertThat(deltaReceived.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(completed.getCount()).isEqualTo(1);
            upstream.get().next(response(new AssistantMessage("好")));
            upstream.get().complete();
            assertThat(completed.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(events).filteredOn(event -> event.type() == AgentEventTypeEnum.TEXT_DELTA)
                    .extracting(AgentEvent::text).containsExactly("你", "好");
            assertThat(events.get(events.size() - 1).text()).isEqualTo("你好");
            assertThat(events.get(events.size() - 1).status()).isEqualTo(AgentStatusEnum.COMPLETED);
        } finally {
            subscription.dispose();
        }
    }

    @Test
    void exposesActualToolExecutionBetweenStreamingModelRounds() {
        AtomicInteger rounds = new AtomicInteger();
        ChatModel model = model(prompt -> {
            if (rounds.incrementAndGet() == 1) {
                return Flux.just(response(toolCall("add-1", "add", "{\"left\":5,\"right\":7}")));
            }
            ToolResponseMessage observation = (ToolResponseMessage) prompt.getInstructions()
                    .get(prompt.getInstructions().size() - 1);
            assertThat(observation.getResponses().get(0).responseData()).isEqualTo("12");
            return Flux.just(response(new AssistantMessage("结果是 ")), response(new AssistantMessage("12")));
        });
        ToolCallback add = FunctionToolCallback.builder("add", (Numbers value) -> value.left() + value.right())
                .description("相加").inputType(Numbers.class).build();

        List<AgentEvent> events = ReactAgent.builder().saver(new MemorySaver()).model(model).tools(add).build()
                .stream("5 + 7", "thread").collectList().block(Duration.ofSeconds(5));

        assertThat(events).extracting(AgentEvent::type).containsExactly(AgentEventTypeEnum.STARTED,
                AgentEventTypeEnum.MODEL_STARTED, AgentEventTypeEnum.MODEL_COMPLETED,
                AgentEventTypeEnum.TOOL_STARTED, AgentEventTypeEnum.TOOL_COMPLETED,
                AgentEventTypeEnum.MODEL_STARTED, AgentEventTypeEnum.TEXT_DELTA,
                AgentEventTypeEnum.TEXT_DELTA, AgentEventTypeEnum.MODEL_COMPLETED, AgentEventTypeEnum.COMPLETED);
        AgentToolCall tool = events.stream().filter(event -> event.type() == AgentEventTypeEnum.TOOL_COMPLETED)
                .findFirst().orElseThrow().tool();
        assertThat(tool.id()).isEqualTo("add-1");
        assertThat(tool.result()).isEqualTo("12");
        assertThat(tool.error()).isFalse();
        assertThat(tool.durationMs()).isNotNegative();
        assertThat(events.get(events.size() - 1).text()).isEqualTo("结果是 12");
    }

    @Test
    void doesNotExecutePartialToolArgumentsBeforeTheModelRoundIsAggregated() throws Exception {
        AtomicInteger executions = new AtomicInteger();
        AtomicInteger rounds = new AtomicInteger();
        AtomicReference<FluxSink<ChatResponse>> upstream = new AtomicReference<>();
        CountDownLatch subscribed = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        ChatModel model = model(prompt -> rounds.incrementAndGet() == 1 ? Flux.create(sink -> {
            upstream.set(sink);
            subscribed.countDown();
        }) : Flux.just(response(new AssistantMessage("完成"))));
        ToolCallback tick = FunctionToolCallback.builder("tick", executions::incrementAndGet)
                .description("计数一次").build();
        Disposable subscription = ReactAgent.builder().saver(new MemorySaver()).model(model).tools(tick).build().stream("执行", "partial")
                .subscribe(event -> { }, failure -> finished.countDown(), finished::countDown);
        try {
            assertThat(subscribed.await(5, TimeUnit.SECONDS)).isTrue();
            ToolCallPart partial = ToolCallPart.of(new AssistantMessage.ToolCall("tick-1", "function", "tick", "{"));
            upstream.get().next(response(AssistantMessage.builder()
                    .parts(List.of(StreamingParts.partial(partial, 0))).build()));
            assertThat(executions.get()).isZero();
            ToolCallPart complete = ToolCallPart.of(new AssistantMessage.ToolCall("tick-1", "function", "tick", "{}"));
            upstream.get().next(response(AssistantMessage.builder()
                    .parts(List.of(StreamingParts.complete(complete, 0))).build()));
            assertThat(executions.get()).isZero();
            upstream.get().complete();
            assertThat(finished.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(executions.get()).isEqualTo(1);
        } finally {
            subscription.dispose();
        }
    }

    @Test
    void rejectedTruncatedToolResponsesEndWithAnErrorAndNoToolSideEffect() {
        AtomicInteger executions = new AtomicInteger();
        ChatModel model = model(prompt -> Flux.just(new ChatResponse(List.of(new Generation(
                toolCall("tick-1", "tick", "{}"), ChatGenerationMetadata.builder()
                        .finishReasonCategory(FinishReasonCategory.TRUNCATED).build())))));
        ToolCallback tick = FunctionToolCallback.builder("tick", executions::incrementAndGet)
                .description("计数一次").build();

        List<AgentEvent> events = ReactAgent.builder().saver(new MemorySaver()).model(model).tools(tick).build()
                .stream("执行", "truncated").collectList().block(Duration.ofSeconds(5));

        assertThat(executions.get()).isZero();
        assertThat(events).noneMatch(event -> event.type() == AgentEventTypeEnum.TOOL_STARTED);
        assertThat(events.get(events.size() - 1).type()).isEqualTo(AgentEventTypeEnum.ERROR);
        assertThat(events.get(events.size() - 1).status()).isEqualTo(AgentStatusEnum.FAILED);
    }

    @Test
    void streamingModelFailuresUseAnExplicitErrorTerminalEvent() {
        ChatModel model = model(prompt -> Flux.concat(Flux.just(response(new AssistantMessage("部分内容"))),
                Flux.error(new IllegalStateException("SECRET-provider-error"))));

        List<AgentEvent> events = ReactAgent.builder().saver(new MemorySaver()).model(model).build()
                .stream("你好", "failed").collectList().block(Duration.ofSeconds(5));

        assertThat(events.get(events.size() - 1).type()).isEqualTo(AgentEventTypeEnum.ERROR);
        assertThat(events.get(events.size() - 1).text()).doesNotContain("SECRET-provider-error");
        assertThat(events).noneMatch(event -> event.type() == AgentEventTypeEnum.COMPLETED);
    }

    @Test
    void streamingIterationLimitDoesNotInventAFinalAnswer() {
        ChatModel model = model(prompt -> Flux.just(response(toolCall("missing-1", "missing", "{}"))));

        List<AgentEvent> events = ReactAgent.builder().saver(new MemorySaver()).model(model).maxIterations(1).build()
                .stream("执行", "limit").collectList().block(Duration.ofSeconds(5));

        AgentEvent terminal = events.get(events.size() - 1);
        assertThat(terminal.type()).isEqualTo(AgentEventTypeEnum.COMPLETED);
        assertThat(terminal.status()).isEqualTo(AgentStatusEnum.ITERATION_LIMIT);
        assertThat(terminal.text()).isNull();
        assertThat(events).anyMatch(event -> event.type() == AgentEventTypeEnum.TOOL_COMPLETED && event.tool().error());
    }

    @Test
    void cancellationDisposesTheUpstreamAndReleasesTheConversation() throws Exception {
        AtomicInteger rounds = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch cancelled = new CountDownLatch(1);
        ChatModel model = model(prompt -> {
            if (rounds.incrementAndGet() > 1) {
                return Flux.just(response(new AssistantMessage("新的回答")));
            }
            return Flux.<ChatResponse>never().doOnSubscribe(subscription -> entered.countDown())
                    .doOnCancel(cancelled::countDown);
        });
        MemorySaver saver = new MemorySaver();
        ReactAgent agent = ReactAgent.builder().saver(saver).model(model).build();
        Disposable subscription = agent.stream("等待", "cancelled").subscribe();
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

        subscription.dispose();

        assertThat(cancelled.await(5, TimeUnit.SECONDS)).isTrue();
        await().atMost(Duration.ofSeconds(5)).until(() ->
                saver.snapshot("cancelled").orElseThrow().runs().get(0).status() == Status.CANCELLED);
        List<AgentEvent> next = agent.stream("新问题", "cancelled").collectList().block(Duration.ofSeconds(5));
        assertThat(next.get(next.size() - 1).text()).isEqualTo("新的回答");
    }

    @Test
    void legacyThoughtFlagsNeverReappearInCompletedPublicText() {
        for (Object marker : List.of(Boolean.TRUE, "true", "TRUE")) {
            ChatModel model = model(prompt -> Flux.just(response(AssistantMessage.builder()
                    .content("SECRET-hidden-thought").properties(Map.of("isThought", marker)).build()),
                    response(new AssistantMessage("公开回答"))));

            List<AgentEvent> events = ReactAgent.builder().saver(new MemorySaver()).model(model).build()
                    .stream("你好", "thought").collectList().block(Duration.ofSeconds(5));

            assertThat(events).extracting(AgentEvent::text).doesNotContain("SECRET-hidden-thought");
            assertThat(events.get(events.size() - 1).text()).isEqualTo("公开回答");
            assertThat(events).allMatch(event -> event.text() == null || !event.text().contains("SECRET"));
        }
    }

    private static ChatModel model(Function<Prompt, Flux<ChatResponse>> streaming) {
        return new ChatModel() {
            @Override
            public ChatResponse call(Prompt prompt) {
                throw new IllegalStateException("流式执行不应调用阻塞模型接口");
            }

            @Override
            public Flux<ChatResponse> stream(Prompt prompt) {
                return streaming.apply(prompt);
            }
        };
    }

    private static ChatResponse response(AssistantMessage message) {
        return new ChatResponse(List.of(new Generation(message)));
    }

    private static AssistantMessage toolCall(String id, String name, String arguments) {
        return AssistantMessage.builder()
                .toolCalls(List.of(new AssistantMessage.ToolCall(id, "function", name, arguments))).build();
    }

    public record Numbers(int left, int right) {
    }
}
