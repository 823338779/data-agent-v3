package com.metricplatform.runtimeimpl.agent;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import com.metricplatform.runtimeimpl.persistence.ConversationStore;
import com.metricplatform.runtimeimpl.persistence.MemorySaver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.FinishReasonCategory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.function.FunctionToolCallback;
import org.springframework.ai.tool.metadata.ToolMetadata;

import reactor.core.publisher.Flux;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ReactAgentTest {

    private static final String DEFAULT_THREAD = "test-thread";

    @Test
    void returnsFinalAnswerAndExecutionStateWithoutCallingTools() {
        ScriptedModel model = new ScriptedModel(prompt -> {
            assertThat(prompt.getSystemMessage().getText()).isEqualTo("请简洁回答");
            assertThat(prompt.getUserMessage().getText()).isEqualTo("你好");
            return new AssistantMessage("你好，我是助手");
        });
        ReactAgent agent = ReactAgent.builder().store(new MemorySaver()).name("assistant").model(model)
                .systemPrompt("请简洁回答").build();

        List<AgentEvent> events = collect(agent, "你好", DEFAULT_THREAD);
        assertThat(events).extracting(AgentEvent::type).containsExactly(AgentEventTypeEnum.STARTED,
                AgentEventTypeEnum.MODEL_STARTED, AgentEventTypeEnum.TEXT_DELTA,
                AgentEventTypeEnum.MODEL_COMPLETED, AgentEventTypeEnum.COMPLETED);
        assertThat(events).extracting(AgentEvent::threadId).containsOnly(DEFAULT_THREAD);
        assertThat(events.get(events.size() - 1)).satisfies(finalEvent -> {
            assertThat(finalEvent.status()).isEqualTo(AgentStatusEnum.COMPLETED);
            assertThat(finalEvent.iteration()).isEqualTo(1);
            assertThat(finalEvent.text()).isEqualTo("你好，我是助手");
        });
    }

    @Test
    void executesMultipleToolsAndFeedsTheirResultsIntoTheNextReasoningRound() {
        ScriptedModel model = new ScriptedModel(
                prompt -> {
                    ToolCallingChatOptions options = (ToolCallingChatOptions) prompt.getOptions();
                    assertThat(options.getToolCallbacks()).extracting(tool -> tool.getToolDefinition().name())
                            .containsExactlyInAnyOrder("add", "multiply");
                    return toolCalls(call("sum", "add", "{\"left\":2,\"right\":3}"),
                            call("product", "multiply", "{\"left\":4,\"right\":5}"));
                },
                prompt -> {
                    ToolResponseMessage observation = lastObservation(prompt);
                    assertThat(observation.getResponses()).extracting(ToolResponseMessage.ToolResponse::id)
                            .containsExactly("sum", "product");
                    assertThat(observation.getResponses()).extracting(ToolResponseMessage.ToolResponse::responseData)
                            .containsExactly("5", "20");
                    return toolCalls(call("total", "add", "{\"left\":5,\"right\":20}"));
                },
                prompt -> {
                    assertThat(lastObservation(prompt).getResponses().get(0).responseData()).isEqualTo("25");
                    return new AssistantMessage("计算结果是 25");
                });
        ReactAgent agent = ReactAgent.builder().saver(new MemorySaver()).model(model).tools(new CalculatorTools()).build();

        List<AgentEvent> events = collect(agent, "计算 (2 + 3) + (4 × 5)", DEFAULT_THREAD);
        AgentEvent result = events.get(events.size() - 1);
        assertThat(result.status()).isEqualTo(AgentStatusEnum.COMPLETED);
        assertThat(result.iteration()).isEqualTo(3);
        assertThat(result.text()).isEqualTo("计算结果是 25");
        assertThat(events).filteredOn(event -> event.type() == AgentEventTypeEnum.TOOL_COMPLETED)
                .extracting(event -> event.tool().result()).containsExactly("5", "20", "25");
    }

    @Test
    void returnsUnknownToolsAsErrorObservationsSoTheModelCanRecover() {
        ScriptedModel model = new ScriptedModel(
                prompt -> toolCalls(call("missing", "not_registered", "{}")),
                prompt -> {
                    assertThat(lastObservation(prompt).getResults().get(0).isError()).isTrue();
                    assertThat(lastObservation(prompt).getResponses().get(0).id()).isEqualTo("missing");
                    return new AssistantMessage("该工具不可用，我会说明限制");
                });

        assertThat(answer(ReactAgent.builder().saver(new MemorySaver()).model(model).build(), "使用工具", DEFAULT_THREAD))
                .isEqualTo("该工具不可用，我会说明限制");
    }

    @Test
    void returnsMalformedArgumentsAsObservationsAndAllowsCorrectedToolCalls() {
        ScriptedModel model = new ScriptedModel(
                prompt -> toolCalls(call("bad", "add", "not-json")),
                prompt -> {
                    assertThat(lastObservation(prompt).getResults().get(0).isError()).isTrue();
                    return toolCalls(call("retry", "add", "{\"left\":7,\"right\":8}"));
                },
                prompt -> {
                    assertThat(lastObservation(prompt).getResponses().get(0).responseData()).isEqualTo("15");
                    return new AssistantMessage("15");
                });

        assertThat(answer(ReactAgent.builder().saver(new MemorySaver()).model(model).tools(new CalculatorTools()).build(), "7 + 8", DEFAULT_THREAD))
                .isEqualTo("15");
    }

    @Test
    void returnsToolRuntimeFailuresAsObservationsInsteadOfAbortingTheLoop() {
        ToolCallback failingTool = FunctionToolCallback.builder("failure", () -> {
            throw new IllegalStateException("暂时不可用");
        }).description("模拟失败").build();
        ScriptedModel model = new ScriptedModel(
                prompt -> toolCalls(call("failed", "failure", "{}")),
                prompt -> {
                    assertThat(lastObservation(prompt).getResults().get(0).isError()).isTrue();
                    return new AssistantMessage("工具失败，无法完成查询");
                });

        assertThat(answer(ReactAgent.builder().saver(new MemorySaver()).model(model).tools(failingTool).build(), "查询", DEFAULT_THREAD))
                .isEqualTo("工具失败，无法完成查询");
    }

    @Test
    void stopsExactlyAtTheIterationLimitAndPreservesPairedToolResults() {
        AtomicInteger modelCalls = new AtomicInteger();
        AtomicInteger toolCalls = new AtomicInteger();
        ChatModel model = streaming(prompt -> {
            int count = modelCalls.incrementAndGet();
            if (count > 2) {
                // 上一 Run 到达上限后，两次已执行工具仍应保存在会话历史中。
                assertThat(prompt.getInstructions()).filteredOn(ToolResponseMessage.class::isInstance).hasSize(2);
                return response(new AssistantMessage("继续完成"));
            }
            return response(toolCalls(call("call-" + count, "tick", "{}")));
        });
        ToolCallback tick = FunctionToolCallback.builder("tick", toolCalls::incrementAndGet)
                .description("计数一次").build();
        ReactAgent agent = ReactAgent.builder().saver(new MemorySaver()).model(model).tools(tick).maxIterations(2).build();

        AgentEvent result = terminal(agent, "重复调用", DEFAULT_THREAD);
        assertThat(result.type()).isEqualTo(AgentEventTypeEnum.COMPLETED);
        assertThat(result.status()).isEqualTo(AgentStatusEnum.ITERATION_LIMIT);
        assertThat(result.iteration()).isEqualTo(2);
        assertThat(result.text()).isNull();
        assertThat(modelCalls.get()).isEqualTo(2);
        assertThat(toolCalls.get()).isEqualTo(2);
        assertThat(answer(agent, "继续", DEFAULT_THREAD)).isEqualTo("继续完成");
    }

    @Test
    void remembersTheSameThreadAndKeepsOtherThreadsIsolated() {
        ScriptedModel model = new ScriptedModel(
                prompt -> new AssistantMessage("记住了张三"),
                prompt -> {
                    assertThat(prompt.getInstructions()).extracting(Message::getText)
                            .containsExactly("你是助手", "我叫张三", "记住了张三", "我叫什么？");
                    return new AssistantMessage("张三");
                },
                prompt -> {
                    assertThat(prompt.getInstructions()).extracting(Message::getText)
                            .containsExactly("你是助手", "我叫什么？");
                    return new AssistantMessage("你还没有告诉我");
                });
        MemorySaver saver = new MemorySaver();
        ReactAgent agent = ReactAgent.builder().saver(saver).model(model).systemPrompt("你是助手").build();

        answer(agent, "我叫张三", "alice");
        ReactAgent next = ReactAgent.builder().saver(saver).model(model).systemPrompt("你是助手").build();
        assertThat(answer(next, "我叫什么？", "alice")).isEqualTo("张三");
        assertThat(answer(agent, "我叫什么？", "bob")).isEqualTo("你还没有告诉我");
        assertThat(new MemorySaver().snapshot("alice")).isEmpty();
    }

    @Test
    void clearingMemoryRemovesEarlierTurnsFromTheNextRequest() {
        ScriptedModel model = new ScriptedModel(
                prompt -> new AssistantMessage("旧回复"),
                prompt -> {
                    assertThat(prompt.getInstructions()).extracting(Message::getText).doesNotContain("旧内容", "旧回复");
                    return new AssistantMessage("新回复");
                });
        ReactAgent agent = ReactAgent.builder().saver(new MemorySaver()).model(model).build();
        answer(agent, "旧内容", "thread");

        agent.clearMemory("thread");

        assertThat(answer(agent, "新内容", "thread")).isEqualTo("新回复");
    }

    @Test
    void toolContextReceivesTheAgentAndConversationIdentity() {
        ToolCallback identity = FunctionToolCallback.builder("identity", (Numbers numbers,
                org.springframework.ai.chat.model.ToolContext context) ->
                context.getContext().get("agentName") + ":" + context.getContext().get("threadId"))
                .description("读取会话标识").inputType(Numbers.class).build();
        ScriptedModel model = new ScriptedModel(
                prompt -> toolCalls(call("identity-call", "identity", "{\"left\":0,\"right\":0}")),
                prompt -> new AssistantMessage(lastObservation(prompt).getResponses().get(0).responseData()));

        assertThat(answer(ReactAgent.builder().saver(new MemorySaver()).name("demo").model(model).tools(identity).build(),
                "读取标识", "session")).contains("demo:session");
    }

    @Test
    void modelFailureCarriesStateAndRetainsPreviouslyExecutedToolResults() {
        IllegalStateException failure = new IllegalStateException("模型服务不可用");
        ScriptedModel model = new ScriptedModel(
                prompt -> toolCalls(call("saved", "add", "{\"left\":1,\"right\":2}")),
                prompt -> { throw failure; },
                prompt -> {
                    assertThat(prompt.getInstructions()).filteredOn(message -> message instanceof ToolResponseMessage)
                            .hasSize(1);
                    return new AssistantMessage("上次工具已经得到 3");
                });
        ReactAgent agent = ReactAgent.builder().saver(new MemorySaver()).model(model).tools(new CalculatorTools()).build();

        List<AgentEvent> events = collect(agent, "计算", "session");
        AgentEvent last = events.get(events.size() - 1);
        assertThat(last.type()).isEqualTo(AgentEventTypeEnum.ERROR);
        assertThat(last.status()).isEqualTo(AgentStatusEnum.FAILED);
        assertThat(last.iteration()).isEqualTo(2);
        assertThat(last.text()).doesNotContain(failure.getMessage());
        assertThat(events).filteredOn(event -> event.type() == AgentEventTypeEnum.TOOL_COMPLETED)
                .extracting(event -> event.tool().result()).containsExactly("3");
        assertThat(answer(agent, "继续", "session")).isEqualTo("上次工具已经得到 3");
    }

    @Test
    void emptyModelResponsesFailWithAnExplicitExecutionState() {
        ReactAgent agent = ReactAgent.builder().saver(new MemorySaver()).model(streaming(prompt -> new ChatResponse(List.of()))).build();
        AgentEvent result = terminal(agent, "你好", DEFAULT_THREAD);
        assertThat(result.type()).isEqualTo(AgentEventTypeEnum.ERROR);
        assertThat(result.status()).isEqualTo(AgentStatusEnum.FAILED);
        assertThat(result.iteration()).isEqualTo(1);
    }

    @ParameterizedTest
    @EnumSource(value = FinishReasonCategory.class, names = {"TRUNCATED", "FILTERED"})
    void rejectsInterruptedTextResponsesInsteadOfReturningPartialAnswers(FinishReasonCategory category) {
        ChatModel model = streaming(prompt -> new ChatResponse(List.of(new Generation(new AssistantMessage("尚未完成的文本"),
                ChatGenerationMetadata.builder().finishReasonCategory(category).build()))));
        ReactAgent agent = ReactAgent.builder().saver(new MemorySaver()).model(model).build();

        List<AgentEvent> events = collect(agent, "完整回答", DEFAULT_THREAD);
        assertThat(events).noneMatch(event -> event.type() == AgentEventTypeEnum.COMPLETED);
        assertThat(events.get(events.size() - 1).status()).isEqualTo(AgentStatusEnum.FAILED);
    }

    @ParameterizedTest
    @EnumSource(value = FinishReasonCategory.class, names = {"TRUNCATED", "FILTERED"})
    void rejectsInterruptedToolBatchesBeforeExecutingAnySideEffects(FinishReasonCategory category) {
        AtomicInteger executions = new AtomicInteger();
        ToolCallback tick = FunctionToolCallback.builder("tick", executions::incrementAndGet)
                .description("执行一次").build();
        ChatModel model = streaming(prompt -> new ChatResponse(List.of(new Generation(toolCalls(call("tick-1", "tick", "{}")),
                ChatGenerationMetadata.builder().finishReasonCategory(category).build()))));
        ReactAgent agent = ReactAgent.builder().saver(new MemorySaver()).model(model).tools(tick).build();

        AgentEvent result = terminal(agent, "执行", DEFAULT_THREAD);
        assertThat(result.type()).isEqualTo(AgentEventTypeEnum.ERROR);
        assertThat(result.status()).isEqualTo(AgentStatusEnum.FAILED);
        assertThat(executions.get()).isZero();
    }

    @Test
    void duplicateToolCallIdsAreRejectedBeforeAnyToolSideEffect() {
        AtomicInteger executions = new AtomicInteger();
        ToolCallback tick = FunctionToolCallback.builder("tick", executions::incrementAndGet)
                .description("执行一次").build();
        ChatModel model = new ScriptedModel(
                prompt -> toolCalls(call("same", "tick", "{}"), call("same", "tick", "{}")),
                prompt -> {
                    assertThat(prompt.getInstructions()).noneMatch(message ->
                            message instanceof AssistantMessage assistant && assistant.hasToolCalls());
                    return new AssistantMessage("重试成功");
                });
        ReactAgent agent = ReactAgent.builder().saver(new MemorySaver()).model(model).tools(tick).build();

        assertThat(terminal(agent, "执行", DEFAULT_THREAD).status()).isEqualTo(AgentStatusEnum.FAILED);
        assertThat(executions.get()).isZero();
        assertThat(answer(agent, "重试", DEFAULT_THREAD)).isEqualTo("重试成功");
    }

    @Test
    void rejectsInvalidConfigurationAndBlankInputs() {
        ChatModel model = streaming(prompt -> response(new AssistantMessage("你好")));
        assertThatIllegalArgumentException().isThrownBy(() -> ReactAgent.builder().saver(new MemorySaver()).build());
        assertThatIllegalArgumentException().isThrownBy(() ->
                ReactAgent.builder().saver(new MemorySaver()).model(model).maxIterations(0).build());
        assertThatIllegalArgumentException().isThrownBy(() -> ReactAgent.builder().saver(new MemorySaver()).model(model).name(" ").build());
        assertThatIllegalArgumentException().isThrownBy(() -> ReactAgent.builder().saver(new MemorySaver()).model(model)
                .tools(new CalculatorTools(), new CalculatorTools()).build());
        ReactAgent agent = ReactAgent.builder().saver(new MemorySaver()).model(model).build();
        assertThatIllegalArgumentException().isThrownBy(() -> agent.stream(" ", DEFAULT_THREAD));
        assertThatIllegalArgumentException().isThrownBy(() -> agent.stream("你好", " "));
        assertThatIllegalArgumentException().isThrownBy(() -> agent.stream("你好", null));
    }

    @Test
    void rejectsUnsupportedToolMetadataInsteadOfIgnoringItsExecutionSemantics() {
        ChatModel model = streaming(prompt -> response(new AssistantMessage("你好")));
        for (ToolMetadata metadata : List.of(ToolMetadata.builder().requiresConfirmation(true).build(),
                ToolMetadata.builder().returnDirect(true).build())) {
            ToolCallback tool = FunctionToolCallback.builder("special", () -> "result")
                    .description("特殊工具").toolMetadata(metadata).build();
            assertThatIllegalArgumentException().isThrownBy(() ->
                    ReactAgent.builder().saver(new MemorySaver()).model(model).tools(tool).build());
        }
    }

    @Test
    void rejectsConcurrentTurnsAndKeepsHistoryForTheNextTurn() throws Exception {
        CountDownLatch firstEntered = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        ChatModel model = streaming(prompt -> {
            if ("第一条".equals(prompt.getUserMessage().getText())) {
                firstEntered.countDown();
                await(releaseFirst);
                return response(new AssistantMessage("第一条回复"));
            }
            assertThat(prompt.getInstructions()).extracting(Message::getText).contains("第一条", "第一条回复", "第二条");
            return response(new AssistantMessage("第二条回复"));
        });
        MemorySaver saver = new MemorySaver();
        ReactAgent agent = ReactAgent.builder().saver(saver).model(model).build();
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<String> first = executor.submit(() -> answer(agent, "第一条", "same-thread"));
            assertThat(firstEntered.await(5, TimeUnit.SECONDS)).isTrue();
            var inProgress = saver.snapshot("same-thread").orElseThrow().runs().get(0);
            assertThatThrownBy(() -> agent.stream("第二条", "same-thread")).isInstanceOf(ConversationStore.Conflict.class);
            assertThatThrownBy(() -> agent.clearMemory("same-thread")).isInstanceOf(ConversationStore.Conflict.class);
            releaseFirst.countDown();
            assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo("第一条回复");
            assertThat(inProgress.entries()).containsExactly(ConversationStore.Entry.user("第一条"));
            assertThat(answer(agent, "第二条", "same-thread")).isEqualTo("第二条回复");
        } finally {
            releaseFirst.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void allowsIndependentConversationsToCallTheModelConcurrently() throws Exception {
        CountDownLatch bothEntered = new CountDownLatch(2);
        ChatModel model = streaming(prompt -> {
            bothEntered.countDown();
            await(bothEntered);
            return response(new AssistantMessage(prompt.getUserMessage().getText()));
        });
        ReactAgent agent = ReactAgent.builder().saver(new MemorySaver()).model(model).build();
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<String> first = executor.submit(() -> answer(agent, "甲", "thread-a"));
            Future<String> second = executor.submit(() -> answer(agent, "乙", "thread-b"));
            assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo("甲");
            assertThat(second.get(5, TimeUnit.SECONDS)).isEqualTo("乙");
        } finally {
            executor.shutdownNow();
        }
    }

    private static List<AgentEvent> collect(ReactAgent agent, String input, String threadId) {
        return agent.stream(input, threadId).collectList().block(Duration.ofSeconds(15));
    }

    private static AgentEvent terminal(ReactAgent agent, String input, String threadId) {
        List<AgentEvent> events = collect(agent, input, threadId);
        return events.get(events.size() - 1);
    }

    private static String answer(ReactAgent agent, String input, String threadId) {
        AgentEvent event = terminal(agent, input, threadId);
        assertThat(event.type()).isEqualTo(AgentEventTypeEnum.COMPLETED);
        assertThat(event.status()).isEqualTo(AgentStatusEnum.COMPLETED);
        return event.text();
    }

    private static ChatModel streaming(Function<Prompt, ChatResponse> generate) {
        return new ChatModel() {
            @Override
            public ChatResponse call(Prompt prompt) {
                throw new AssertionError("Agent 不得调用非流式模型");
            }

            @Override
            public Flux<ChatResponse> stream(Prompt prompt) {
                return Flux.defer(() -> Flux.just(generate.apply(prompt)));
            }
        };
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("等待并发测试条件超时");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("并发测试被中断", exception);
        }
    }

    private static AssistantMessage.ToolCall call(String id, String name, String arguments) {
        return new AssistantMessage.ToolCall(id, "function", name, arguments);
    }

    private static AssistantMessage toolCalls(AssistantMessage.ToolCall... calls) {
        return AssistantMessage.builder().toolCalls(List.of(calls)).build();
    }

    private static ToolResponseMessage lastObservation(Prompt prompt) {
        List<Message> messages = prompt.getInstructions();
        assertThat(messages.get(messages.size() - 1)).isInstanceOf(ToolResponseMessage.class);
        return (ToolResponseMessage) messages.get(messages.size() - 1);
    }

    private static ChatResponse response(AssistantMessage message) {
        return new ChatResponse(List.of(new Generation(message)));
    }

    public record Numbers(int left, int right) {
    }

    public static class CalculatorTools {

        @Tool(description = "将两个整数相加")
        public int add(int left, int right) {
            return left + right;
        }

        @Tool(description = "将两个整数相乘")
        public int multiply(int left, int right) {
            return left * right;
        }
    }

    private static class ScriptedModel implements ChatModel {

        private final Queue<Function<Prompt, AssistantMessage>> steps;

        @SafeVarargs
        ScriptedModel(Function<Prompt, AssistantMessage>... steps) {
            this.steps = new ArrayDeque<>(Arrays.asList(steps));
        }

        @Override
        public ChatResponse call(Prompt prompt) {
            throw new AssertionError("Agent 不得调用非流式模型");
        }

        @Override
        public Flux<ChatResponse> stream(Prompt prompt) {
            return Flux.defer(() -> Flux.just(response(this.steps.remove().apply(prompt))));
        }
    }
}
