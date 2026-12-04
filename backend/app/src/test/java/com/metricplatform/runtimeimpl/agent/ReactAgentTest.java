package com.metricplatform.runtimeimpl.agent;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import com.metricplatform.runtimeimpl.PostgresSupport;
import com.metricplatform.runtimeimpl.persistence.ActiveConversationRunException;
import com.metricplatform.runtimeimpl.persistence.ConversationRunStatus;
import com.metricplatform.runtimeimpl.persistence.PostgresSaver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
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

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import reactor.core.publisher.Flux;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 验证每次提问的模型迭代、工具配对、会话隔离和终态。 */
@SpringBootTest
class ReactAgentTest extends PostgresSupport {

    /** 存储本次测试的运行和工具回执，支持从实际历史续问。 */
    @Autowired private PostgresSaver saver;

    /** 每个用例使用独立会话，隔离共享测试库中的运行记录。 */
    private final String sessionId = UUID.randomUUID().toString();

    @Test
    void anAgentAcceptsOnlyOneTurn() {
        ChatModel model = new ScriptedModel(prompt -> new AssistantMessage("第一条回复"));
        ReactAgent agent = ReactAgent.builder().saver(saver).model(model).build();
        Flux<AgentEvent> first = agent.stream("第一条", sessionId);
        String otherSession = sessionId + "-other";

        assertThatThrownBy(() -> agent.stream("第二条", otherSession)).isInstanceOf(IllegalStateException.class);
        assertThat(first.blockLast(Duration.ofSeconds(5)).getTerminalStatus()).isEqualTo(AgentTerminalStatus.COMPLETED);
        assertThatThrownBy(() -> agent.stream("再问", sessionId)).isInstanceOf(IllegalStateException.class);
        assertThat(saver.snapshot(otherSession)).isEmpty();
        assertThat(saver.snapshot(sessionId).orElseThrow().getRuns()).hasSize(1);
    }

    @Test
    void returnsFinalAnswerAndExecutionStateWithoutCallingTools() {
        ScriptedModel model = new ScriptedModel(prompt -> {
            assertThat(prompt.getSystemMessage().getText()).isEqualTo("请简洁回答");
            assertThat(prompt.getUserMessage().getText()).isEqualTo("你好");
            return new AssistantMessage("你好，我是助手");
        });
        ReactAgent agent = ReactAgent.builder().saver(saver).name("assistant").model(model)
                .systemPrompt("请简洁回答").build();

        List<AgentEvent> events = collect(agent, "你好", sessionId);
        assertThat(events).extracting(AgentEvent::getType).containsExactly(AgentEventTypeEnum.STARTED,
                AgentEventTypeEnum.MODEL_STARTED, AgentEventTypeEnum.TEXT_DELTA,
                AgentEventTypeEnum.MODEL_COMPLETED, AgentEventTypeEnum.COMPLETED);
        assertThat(events).extracting(AgentEvent::getSessionId).containsOnly(sessionId);
        assertThat(events.get(events.size() - 1)).satisfies(finalEvent -> {
            assertThat(finalEvent.getTerminalStatus()).isEqualTo(AgentTerminalStatus.COMPLETED);
            assertThat(finalEvent.getModelIteration()).isEqualTo(1);
            assertThat(finalEvent.getText()).isEqualTo("你好，我是助手");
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
        ReactAgent agent = ReactAgent.builder().saver(saver).model(model).tools(new CalculatorTools()).build();

        List<AgentEvent> events = collect(agent, "计算 (2 + 3) + (4 × 5)", sessionId);
        AgentEvent result = events.get(events.size() - 1);
        assertThat(result.getTerminalStatus()).isEqualTo(AgentTerminalStatus.COMPLETED);
        assertThat(result.getModelIteration()).isEqualTo(3);
        assertThat(result.getText()).isEqualTo("计算结果是 25");
        assertThat(events).filteredOn(event -> event.getType() == AgentEventTypeEnum.TOOL_COMPLETED)
                .extracting(event -> event.getToolCall().getResult()).containsExactly("5", "20", "25");
    }

    @Test
    void builtAgentsResolveToolsFromTheirOwnRegistrationSnapshot() {
        ChatModel model = streaming(prompt -> {
            if (prompt.getLastUserOrToolResponseMessage() instanceof UserMessage) {
                return response(toolCalls(call("version-1", "version", "{}")));
            }
            return response(new AssistantMessage(lastObservation(prompt).getResponses().get(0).responseData()));
        });
        ToolCallback first = FunctionToolCallback.builder("version", () -> 1).description("版本").build();
        ToolCallback second = FunctionToolCallback.builder("version", () -> 2).description("版本").build();
        ReactAgent.Builder builder = ReactAgent.builder().model(model).saver(saver).tools(first);
        ReactAgent original = builder.build();
        ReactAgent updated = builder.toolCallbacks(List.of(second)).build();

        assertThat(answer(original, "查询版本", sessionId)).isEqualTo("1");
        assertThat(answer(updated, "查询版本", sessionId)).isEqualTo("2");
        assertThatIllegalArgumentException().isThrownBy(() -> builder.tools(first).build())
                .withMessageContaining("version");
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

        assertThat(answer(ReactAgent.builder().saver(saver).model(model).build(), "使用工具", sessionId))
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

        assertThat(answer(ReactAgent.builder().saver(saver).model(model).tools(new CalculatorTools()).build(), "7 + 8", sessionId))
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

        assertThat(answer(ReactAgent.builder().saver(saver).model(model).tools(failingTool).build(), "查询", sessionId))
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
        ReactAgent.Builder agents = ReactAgent.builder().saver(saver).model(model).tools(tick).maxIterations(2);

        AgentEvent result = terminal(agents.build(), "重复调用", sessionId);
        assertThat(result.getType()).isEqualTo(AgentEventTypeEnum.COMPLETED);
        assertThat(result.getTerminalStatus()).isEqualTo(AgentTerminalStatus.ITERATION_LIMIT);
        assertThat(result.getModelIteration()).isEqualTo(2);
        assertThat(result.getText()).isNull();
        assertThat(modelCalls.get()).isEqualTo(2);
        assertThat(toolCalls.get()).isEqualTo(2);
        assertThat(answer(agents.build(), "继续", sessionId)).isEqualTo("继续完成");
    }

    @Test
    void remembersTheSameSessionAndKeepsOtherSessionsIsolated() {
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
        ReactAgent.Builder agents = ReactAgent.builder().saver(saver).model(model).systemPrompt("你是助手");

        answer(agents.build(), "我叫张三", "alice");
        assertThat(answer(agents.build(), "我叫什么？", "alice")).isEqualTo("张三");
        assertThat(answer(agents.build(), "我叫什么？", "bob")).isEqualTo("你还没有告诉我");
        assertThat(saver.snapshot("alice").orElseThrow().getRuns()).hasSize(2);
    }

    @Test
    void clearingMemoryRemovesEarlierTurnsFromTheNextRequest() {
        ScriptedModel model = new ScriptedModel(
                prompt -> new AssistantMessage("旧回复"),
                prompt -> {
                    assertThat(prompt.getInstructions()).extracting(Message::getText).doesNotContain("旧内容", "旧回复");
                    return new AssistantMessage("新回复");
                });
        ReactAgent.Builder agents = ReactAgent.builder().saver(saver).model(model);
        ReactAgent agent = agents.build();
        answer(agent, "旧内容", sessionId);

        agent.clearMemory(sessionId);

        assertThat(answer(agents.build(), "新内容", sessionId)).isEqualTo("新回复");
    }

    @Test
    void toolContextReceivesTheAgentAndConversationIdentity() {
        ToolCallback identity = FunctionToolCallback.builder("identity", (ArithmeticOperands numbers,
                org.springframework.ai.chat.model.ToolContext context) ->
                context.getContext().get("agentName") + ":" + context.getContext().get("sessionId"))
                .description("读取会话标识").inputType(ArithmeticOperands.class).build();
        ScriptedModel model = new ScriptedModel(
                prompt -> toolCalls(call("identity-call", "identity", "{\"left\":0,\"right\":0}")),
                prompt -> new AssistantMessage(lastObservation(prompt).getResponses().get(0).responseData()));

        assertThat(answer(ReactAgent.builder().saver(saver).name("demo").model(model).tools(identity).build(),
                "读取标识", "session")).contains("demo:session");
    }

    @Test
    void replaysOnlyCompleteSpringAiToolBatchesWhenLaterCallsReuseAnId() {
        String runId = saver.begin(sessionId, new UserMessage("执行两批工具")).getRunId();
        var reusedCall = call("same-id", "add", "{}");
        saver.appendAssistant(runId, 1, 1, toolCalls(reusedCall));
        saver.appendToolResult(runId, 2, 1, 1, new ToolResultPart("same-id", "add",
                List.of(TextPart.of("首批工具报错")), true, null, Map.of()), 9L);

        saver.appendAssistant(runId, 3, 2, toolCalls(reusedCall, call("unconfirmed", "add", "{}")));
        saver.appendToolResult(runId, 4, 2, 3, new ToolResultPart("same-id", "add",
                List.of(TextPart.of("第二批部分完成")), false, null, Map.of()), 12L);
        saver.finish(runId, ConversationRunStatus.CANCELLED, "已停止", 5, 2, null);

        var runs = saver.snapshot(sessionId).orElseThrow().getRuns();
        assertThat(runs.get(0).getMessages()).extracting(Object::getClass).containsExactly(
                UserMessage.class, AssistantMessage.class, ToolResponseMessage.class,
                AssistantMessage.class, ToolResponseMessage.class);
        var history = ConversationTranscript.replay(runs);
        assertThat(history).extracting(Object::getClass)
                .containsExactly(UserMessage.class, AssistantMessage.class, ToolResponseMessage.class);
        var result = ((ToolResponseMessage) history.get(2)).getResults().get(0);
        assertThat(result.isError()).isTrue();
        assertThat(result.toToolResponse().responseData()).isEqualTo("首批工具报错");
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
        ReactAgent.Builder agents = ReactAgent.builder().saver(saver).model(model).tools(new CalculatorTools());

        List<AgentEvent> events = collect(agents.build(), "计算", sessionId);
        AgentEvent last = events.get(events.size() - 1);
        assertThat(last.getType()).isEqualTo(AgentEventTypeEnum.ERROR);
        assertThat(last.getTerminalStatus()).isEqualTo(AgentTerminalStatus.FAILED);
        assertThat(last.getModelIteration()).isEqualTo(2);
        assertThat(last.getText()).doesNotContain(failure.getMessage());
        assertThat(events).filteredOn(event -> event.getType() == AgentEventTypeEnum.TOOL_COMPLETED)
                .extracting(event -> event.getToolCall().getResult()).containsExactly("3");
        assertThat(answer(agents.build(), "继续", sessionId)).isEqualTo("上次工具已经得到 3");
    }

    @Test
    void emptyModelResponsesFailWithAnExplicitExecutionState() {
        ReactAgent agent = ReactAgent.builder().saver(saver).model(streaming(prompt -> new ChatResponse(List.of()))).build();
        AgentEvent result = terminal(agent, "你好", sessionId);
        assertThat(result.getType()).isEqualTo(AgentEventTypeEnum.ERROR);
        assertThat(result.getTerminalStatus()).isEqualTo(AgentTerminalStatus.FAILED);
        assertThat(result.getModelIteration()).isEqualTo(1);
    }

    @ParameterizedTest
    @EnumSource(value = FinishReasonCategory.class, names = {"TRUNCATED", "FILTERED"})
    void rejectsInterruptedTextResponsesInsteadOfReturningPartialAnswers(FinishReasonCategory category) {
        ChatModel model = streaming(prompt -> new ChatResponse(List.of(new Generation(new AssistantMessage("尚未完成的文本"),
                ChatGenerationMetadata.builder().finishReasonCategory(category).build()))));
        ReactAgent agent = ReactAgent.builder().saver(saver).model(model).build();

        List<AgentEvent> events = collect(agent, "完整回答", sessionId);
        assertThat(events).noneMatch(event -> event.getType() == AgentEventTypeEnum.COMPLETED);
        assertThat(events.get(events.size() - 1).getTerminalStatus()).isEqualTo(AgentTerminalStatus.FAILED);
    }

    @ParameterizedTest
    @EnumSource(value = FinishReasonCategory.class, names = {"TRUNCATED", "FILTERED"})
    void rejectsInterruptedToolBatchesBeforeExecutingAnySideEffects(FinishReasonCategory category) {
        AtomicInteger executions = new AtomicInteger();
        ToolCallback tick = FunctionToolCallback.builder("tick", executions::incrementAndGet)
                .description("执行一次").build();
        ChatModel model = streaming(prompt -> new ChatResponse(List.of(new Generation(toolCalls(call("tick-1", "tick", "{}")),
                ChatGenerationMetadata.builder().finishReasonCategory(category).build()))));
        ReactAgent agent = ReactAgent.builder().saver(saver).model(model).tools(tick).build();

        AgentEvent result = terminal(agent, "执行", sessionId);
        assertThat(result.getType()).isEqualTo(AgentEventTypeEnum.ERROR);
        assertThat(result.getTerminalStatus()).isEqualTo(AgentTerminalStatus.FAILED);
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
        ReactAgent.Builder agents = ReactAgent.builder().saver(saver).model(model).tools(tick);

        assertThat(terminal(agents.build(), "执行", sessionId).getTerminalStatus()).isEqualTo(AgentTerminalStatus.FAILED);
        assertThat(executions.get()).isZero();
        assertThat(answer(agents.build(), "重试", sessionId)).isEqualTo("重试成功");
    }

    @Test
    void rejectsInvalidConfigurationAndBlankInputs() {
        ChatModel model = streaming(prompt -> response(new AssistantMessage("你好")));
        assertThatIllegalArgumentException().isThrownBy(() -> ReactAgent.builder().saver(saver).build());
        assertThatIllegalArgumentException().isThrownBy(() ->
                ReactAgent.builder().saver(saver).model(model).maxIterations(0).build());
        assertThatIllegalArgumentException().isThrownBy(() -> ReactAgent.builder().saver(saver).model(model).name(" ").build());
        assertThatIllegalArgumentException().isThrownBy(() -> ReactAgent.builder().saver(saver).model(model)
                .tools(new CalculatorTools(), new CalculatorTools()).build());
        ReactAgent agent = ReactAgent.builder().saver(saver).model(model).build();
        assertThatIllegalArgumentException().isThrownBy(() -> agent.stream(" ", sessionId));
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
                    ReactAgent.builder().saver(saver).model(model).tools(tool).build());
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
        ReactAgent.Builder agents = ReactAgent.builder().saver(saver).model(model);
        ReactAgent agent = agents.build();
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<String> first = executor.submit(() -> answer(agent, "第一条", "same-session"));
            assertThat(firstEntered.await(5, TimeUnit.SECONDS)).isTrue();
            var inProgress = saver.snapshot("same-session").orElseThrow().getRuns().get(0);
            assertThatThrownBy(() -> agents.build().stream("第二条", "same-session"))
                    .isInstanceOf(ActiveConversationRunException.class);
            assertThatThrownBy(() -> agent.clearMemory("same-session"))
                    .isInstanceOf(ActiveConversationRunException.class);
            releaseFirst.countDown();
            assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo("第一条回复");
            assertThat(inProgress.getMessages()).singleElement().isInstanceOfSatisfying(UserMessage.class,
                    question -> assertThat(question.getText()).isEqualTo("第一条"));
            assertThat(answer(agents.build(), "第二条", "same-session")).isEqualTo("第二条回复");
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
        ReactAgent.Builder agents = ReactAgent.builder().saver(saver).model(model);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<String> first = executor.submit(() -> answer(agents.build(), "甲", "session-a"));
            Future<String> second = executor.submit(() -> answer(agents.build(), "乙", "session-b"));
            assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo("甲");
            assertThat(second.get(5, TimeUnit.SECONDS)).isEqualTo("乙");
        } finally {
            executor.shutdownNow();
        }
    }

    private static List<AgentEvent> collect(ReactAgent agent, String input, String sessionId) {
        return agent.stream(input, sessionId).collectList().block(Duration.ofSeconds(15));
    }

    private static AgentEvent terminal(ReactAgent agent, String input, String sessionId) {
        List<AgentEvent> events = collect(agent, input, sessionId);
        return events.get(events.size() - 1);
    }

    private static String answer(ReactAgent agent, String input, String sessionId) {
        AgentEvent event = terminal(agent, input, sessionId);
        assertThat(event.getType()).isEqualTo(AgentEventTypeEnum.COMPLETED);
        assertThat(event.getTerminalStatus()).isEqualTo(AgentTerminalStatus.COMPLETED);
        return event.getText();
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

    /** 供注解工具注册和多步模型迭代测试使用的算术工具。 */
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

    /** 按预设顺序检查 Prompt 并返回下一条助手消息的测试模型。 */
    private static class ScriptedModel implements ChatModel {

        /** 按模型调用顺序消费的响应脚本。 */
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
