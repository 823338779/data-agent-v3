package com.metricplatform.runtimeimpl.persistence;

import static com.metricplatform.runtimeimpl.persistence.MultiAccountMigrationIT.ADMIN;

import java.math.BigInteger;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import com.metricplatform.runtimeimpl.RuntimeImplApplication;
import com.metricplatform.runtimeimpl.agent.ModelHook;
import static com.metricplatform.runtimeimpl.agent.TestHooks.beforeModel;
import com.metricplatform.runtimeimpl.agent.AgentTerminalStatus;
import com.metricplatform.runtimeimpl.agent.OverAllState.ReplaceAllWith;
import com.metricplatform.runtimeimpl.agent.ReactAgent;
import com.metricplatform.runtimeimpl.agent.SummarizationHook;
import com.metricplatform.runtimeimpl.helper.ConversationTranscript;
import com.metricplatform.runtimeimpl.helper.SummarizationHelper;
import com.metricplatform.runtimeimpl.persistence.service.HistoryMessageService;
import com.metricplatform.runtimeimpl.persistence.service.HistorySessionService;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import reactor.core.publisher.Flux;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PostgresSaverIT {
    @Test
    void preservesFloatingPointTypesAfterJsonbNormalization() {
        try (PostgreSQLContainer db = new PostgreSQLContainer("postgres:16-alpine")) {
            db.start();
            try (ConfigurableApplicationContext app = startApp(db)) {
                RunStartContext run = app.getBean(PostgresSaver.class).begin(ADMIN, "numbers", new UserMessage("问题"));
                CheckpointSaver checkpoints = app.getBean(CheckpointSaver.class);
                List<Double> numbers = List.of(10_000_000d, 1.25e20, 1.25e-20,
                        Double.MIN_VALUE, Double.MAX_VALUE, 1d, -1e8);
                checkpoints.put(ADMIN, "numbers", run.getRunId(), Map.of("messages", List.of(), "numbers", numbers,
                        "float", 10_000_000f, "ratio", 10_000_000d));
                Map<String, Object> restored = checkpoints.getLatest(ADMIN, "numbers").orElseThrow().state();
                assertThat(restored.get("numbers")).isEqualTo(numbers);
                assertThat(restored).containsEntry("float", 10_000_000d).containsEntry("ratio", 10_000_000d);
            }
        }
    }

    @Test
    void returnsStoredSnapshotsAndRefreshesLatestWithinTheSameTransaction() {
        try (PostgreSQLContainer db = new PostgreSQLContainer("postgres:16-alpine")) {
            db.start();
            try (ConfigurableApplicationContext app = startApp(db)) {
                RunStartContext run = app.getBean(PostgresSaver.class).begin(ADMIN, "direct", new UserMessage("问题"));
                CheckpointSaver checkpoints = app.getBean(CheckpointSaver.class);
                TransactionTemplate transactions = new TransactionTemplate(
                        app.getBean(PlatformTransactionManager.class));
                transactions.executeWithoutResult(transaction -> {
                    assertThat(checkpoints.getLatest(ADMIN, "direct")).isEmpty();
                    Checkpoint first = checkpoints.put(ADMIN, "direct", run.getRunId(),
                            Map.of("messages", List.of(), "round", 1));
                    assertThat(first.checkpointId()).isPositive();
                    assertThat(first.createdAt()).isNotNull();
                    assertThat(checkpoints.getLatest(ADMIN, "direct")).contains(first);
                    Checkpoint second = checkpoints.put(ADMIN, "direct", run.getRunId(),
                            Map.of("messages", List.of(), "round", 2));
                    assertThat(second.checkpointId()).isGreaterThan(first.checkpointId());
                    assertThat(checkpoints.getLatest(ADMIN, "direct")).contains(second);
                    Checkpoint third = checkpoints.put(ADMIN, "direct", run.getRunId(), second.state());
                    assertThat(third.checkpointId()).isGreaterThan(second.checkpointId());
                    assertThat(checkpoints.getLatest(ADMIN, "direct")).contains(third);
                });
            }
        }
    }

    @Test
    void roundTripsCompleteStateAndSelectsLatestCheckpoint() {
        try (PostgreSQLContainer db = new PostgreSQLContainer("postgres:16-alpine")) {
            db.start();
            try (ConfigurableApplicationContext app = startApp(db)) {
                Saver saver = app.getBean(PostgresSaver.class).forUser(ADMIN);
                CheckpointSaver checkpoints = app.getBean(CheckpointSaver.class);
                UserMessage question = UserMessage.builder().text("查订单")
                        .metadata(Map.of("messageId", "question-1", "details", Map.of("source", "订单"))).build();
                AssistantMessage answer = AssistantMessage.builder().parts(List.of(
                        TextPart.of("已发货"), TextPart.of("，明天送达").withAttributes(Map.of("source", "物流"))))
                        .properties(Map.of("messageId", "answer-1")).build();
                String runId = saver.begin("orders", question).getRunId();
                saver.finishCompleted(runId, 1, 1, Map.of("messages", List.of(question, answer), "checkedRound", 1), answer);
                Checkpoint previous = checkpoints.getLatest(ADMIN, "orders").orElseThrow();
                assertThat(previous.sessionId()).isEqualTo("orders");
                assertThat(previous.runId()).isEqualTo(runId);
                assertThat(previous.createdAt()).isNotNull();
                assertThat(messages(previous.state())).containsExactly(question, answer);

                RunStartContext next = saver.begin("orders", new UserMessage("继续"));
                assertThat(next.isCheckpointRestored()).isTrue();
                assertThat(next.getState()).isEqualTo(previous.state());
                LinkedHashMap<String, Object> state = new LinkedHashMap<>();
                state.put("messages", List.of(question, answer));
                state.put("checkedRound", 2);
                state.put("smallLong", 2L);
                state.put("large", 3_000_000_000L);
                state.put("huge", new BigInteger("9223372036854775808"));
                state.put("ratio", 1.25d);
                state.put("optional", null);
                state.put("details", Map.of("items", Arrays.asList("first", null, true)));
                saver.finishCompleted(next.getRunId(), 1, 1, state, answer);
                Checkpoint latest = checkpoints.getLatest(ADMIN, "orders").orElseThrow();
                assertThat(latest.checkpointId()).isGreaterThan(previous.checkpointId());
                assertThat(latest.runId()).isEqualTo(next.getRunId());
                assertThat(latest.state()).containsEntry("checkedRound", 2).containsEntry("smallLong", 2)
                        .containsEntry("large", 3_000_000_000L).containsEntry("huge", new BigInteger("9223372036854775808"))
                        .containsEntry("ratio", 1.25d).containsEntry("optional", null)
                        .containsEntry("details", state.get("details"));
                assertThat(messages(latest.state())).containsExactly(question, answer);
                assertThat(checkpoints.getLatest(ADMIN, "other")).isEmpty();
                latest.state().put("checkedRound", 99);
                assertThat(checkpoints.getLatest(ADMIN, "orders").orElseThrow().state()).containsEntry("checkedRound", 2);
            }
        }
    }

    @Test
    void restoresTheThirdCompressionAfterRestartAndKeepsAllOriginalTurns() {
        try (PostgreSQLContainer db = new PostgreSQLContainer("postgres:16-alpine")) {
            db.start();
            JdbcTemplate jdbc = new JdbcTemplate(
                    new DriverManagerDataSource(db.getJdbcUrl(), db.getUsername(), db.getPassword()));
            ArrayList<Prompt> requests = new ArrayList<>();
            ArrayList<Integer> checkpointsBeforeReply = new ArrayList<>();
            ChatModel model = mock(ChatModel.class);
            when(model.stream(any(Prompt.class))).thenAnswer(call -> {
                Prompt prompt = call.getArgument(0);
                requests.add(prompt);
                checkpointsBeforeReply.add(jdbc.queryForObject("SELECT count(*) FROM chat_checkpoint", Integer.class));
                String answer = prompt.getUserMessage().getText() + "的原始回答".repeat(15);
                return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage(answer)))));
            });
            AtomicInteger count = new AtomicInteger();
            SummarizationHook hook = new SummarizationHook(prompt -> new ChatResponse(List.of(
                    new Generation(new AssistantMessage("{\"进度\":\"摘要" + count.incrementAndGet() + "\"}")))), 1, 1);
            try (ConfigurableApplicationContext app = startApp(db)) {
                ReactAgent.Builder agent = new ReactAgent.Builder().saver(app.getBean(PostgresSaver.class).forUser(ADMIN)).model(model)
                        .systemPrompt("固定指令").hooks(List.of(hook, beforeModel((state, config) -> CompletableFuture.completedFuture(
                                Map.of("checkedRound", state.value("checkedRound", Integer.class).orElse(0) + 1)))));
                for (int i = 1; i <= 4; i++) {
                    assertThat(agent.build().stream("问题" + i, "history").blockLast(Duration.ofSeconds(10))
                            .getTerminalStatus()).isEqualTo(AgentTerminalStatus.COMPLETED);
                }
                assertThat(count.get()).isEqualTo(3);
                assertThat(checkpointsBeforeReply).containsExactly(0, 1, 2, 3);
                assertThat(jdbc.queryForObject("SELECT count(*) FROM chat_checkpoint", Integer.class)).isEqualTo(4);
                assertThat(jdbc.queryForObject("SELECT count(*) FROM ai_session_event WHERE message_type IS NULL", Integer.class))
                        .isZero();
            }
            try (ConfigurableApplicationContext app = startApp(db)) {
                Saver saver = app.getBean(PostgresSaver.class).forUser(ADMIN);
                ModelHook restoredState = beforeModel((state, config) -> {
                    assertThat(state.value("checkedRound", Integer.class)).contains(4);
                    assertThat(state.value(ConversationTranscript.MODEL_ITERATION, Integer.class)).contains(1);
                    return CompletableFuture.completedFuture(Map.of());
                });
                ReactAgent.Builder agent = new ReactAgent.Builder().saver(saver).model(model).systemPrompt("新配置指令")
                        .hooks(List.of(restoredState));
                agent.build().stream("问题5", "history").blockLast(Duration.ofSeconds(10));
                assertThat(requests.get(4).getInstructions()).extracting(Message::getText)
                        .containsSubsequence("固定指令", "历史摘要\n{\"进度\":\"摘要3\"}", "问题4", "问题4" + "的原始回答".repeat(15), "问题5");
                assertThat(requests.get(4).getInstructions()).hasSize(6);
                assertThat(SummarizationHelper.isSummary(requests.get(4).getInstructions().get(1))).isTrue();

                agent.build().stream("问题6", "history").blockLast(Duration.ofSeconds(10));
                assertThat(requests.get(5).getInstructions()).extracting(Message::getText)
                        .containsSubsequence("固定指令", "历史摘要\n{\"进度\":\"摘要3\"}", "问题4", "问题4" + "的原始回答".repeat(15),
                                "问题5", "问题5" + "的原始回答".repeat(15), "问题6");
                List<ConversationRun> original = saver.snapshot("history").orElseThrow().getRuns();
                assertThat(original).hasSize(6);
                for (int i = 1; i <= original.size(); i++) {
                    assertThat(original.get(i - 1).getMessages()).extracting(Message::getText)
                            .containsExactly("问题" + i, "问题" + i + "的原始回答".repeat(15));
                }
                assertThat(saver.begin("other", new UserMessage("另一个会话")).getState()).isEmpty();
                saver.clear("history");
                assertThat(saver.begin("history", new UserMessage("重新开始")).getState()).isEmpty();
            }
        }
    }

    @ParameterizedTest
    @EnumSource(value = ConversationRunStatus.class,
            names = {"FAILED", "CANCELLED", "ITERATION_LIMIT"})
    void restoresOnlyTheLastCompletedStateAfterIncompleteRun(ConversationRunStatus status) {
        try (PostgreSQLContainer db = new PostgreSQLContainer("postgres:16-alpine")) {
            db.start();
            try (ConfigurableApplicationContext app = startApp(db)) {
                Saver saver = app.getBean(PostgresSaver.class).forUser(ADMIN);
                UserMessage question = new UserMessage("查订单");
                String runId = saver.begin("tools", question).getRunId();
                AssistantMessage lookup = AssistantMessage.builder().toolCalls(List.of(
                        new AssistantMessage.ToolCall("first", "function", "lookup", "{\"id\":1}"))).build();
                ToolResultPart error = new ToolResultPart("first", "lookup", List.of(TextPart.of("未找到")),
                        true, null, Map.of());
                saver.appendAssistant(runId, 1, 1, lookup);
                saver.appendToolResult(runId, 2, 1, 1, error, 8);
                saver.begin("other", new UserMessage("其他会话的消息"));
                JdbcTemplate jdbc = app.getBean(JdbcTemplate.class);
                assertThat(jdbc.queryForObject("SELECT count(*) FROM chat_checkpoint", Integer.class)).isZero();
                AssistantMessage answer = new AssistantMessage("首轮回答");
                Map<String, Object> completedState = Map.of(
                        "messages", List.of(SummarizationHelper.summaryMessage("已知条件"), question, lookup,
                                ToolResponseMessage.builder().result(error).build(), answer),
                        "checkedRound", 2);
                saver.finishCompleted(runId, 3, 2, completedState, answer);

                String secondRunId = saver.begin("tools", new UserMessage("重查订单")).getRunId();
                AssistantMessage retry = AssistantMessage.builder().toolCalls(List.of(
                        new AssistantMessage.ToolCall("second", "function", "lookup", "{\"id\":2}"))).build();
                ToolResultPart success = new ToolResultPart("second", "lookup", List.of(TextPart.of("已发货")),
                        false, null, Map.of());
                saver.appendAssistant(secondRunId, 1, 1, retry);
                saver.appendToolResult(secondRunId, 2, 1, 1, success, 5);
                AssistantMessage unfinished = AssistantMessage.builder().toolCalls(List.of(
                        new AssistantMessage.ToolCall("third", "function", "lookup", "{}"))).build();
                saver.appendAssistant(secondRunId, 3, 2, unfinished);
                saver.finishIncomplete(secondRunId, status, "已停止", 4, 2, new AssistantMessage("部分正文"));

                assertThat(jdbc.queryForObject("SELECT count(*) FROM chat_checkpoint", Integer.class)).isOne();
                Map<String, Object> restored = saver.begin("tools", new UserMessage("继续")).getState();
                assertThat(restored).isEqualTo(completedState);
                assertThat(((ToolResponseMessage) messages(restored).get(3)).getResults()).containsExactly(error);
                List<Message> original = saver.snapshot("tools").orElseThrow().getRuns().get(1).getMessages();
                assertThat(original).hasSize(5);
                assertThat(((AssistantMessage) original.get(3)).getToolCalls()).containsExactlyElementsOf(unfinished.getToolCalls());
                assertThat(original.get(4).getText()).isEqualTo("部分正文");
            }
        }
    }

    @Test
    void waitsForTheFinalReplyAcrossToolRoundsAndSkipsUnfinishedRuns() {
        try (PostgreSQLContainer db = new PostgreSQLContainer("postgres:16-alpine")) {
            db.start();
            try (ConfigurableApplicationContext app = startApp(db)) {
                JdbcTemplate jdbc = app.getBean(JdbcTemplate.class);
                Saver saver = app.getBean(PostgresSaver.class).forUser(ADMIN);
                ChatModel model = mock(ChatModel.class);
                ArrayList<Integer> countsDuringInference = new ArrayList<>();
                AssistantMessage toolCall = AssistantMessage.builder().toolCalls(List.of(
                        new AssistantMessage.ToolCall("lookup", "function", "lookup", "{}"))).build();
                when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
                    countsDuringInference.add(jdbc.queryForObject("SELECT count(*) FROM chat_checkpoint", Integer.class));
                    if (countsDuringInference.size() == 4) return Flux.error(new IllegalStateException("模型调用失败"));
                    AssistantMessage reply = countsDuringInference.size() == 3
                            ? new AssistantMessage("完成查询") : toolCall;
                    return Flux.just(new ChatResponse(List.of(new Generation(reply))));
                });
                ModelHook replaceWindow = beforeModel((state, config) -> CompletableFuture.completedFuture(
                        Map.of(ModelHook.MESSAGES, new ReplaceAllWith(state.messages()))));
                ReactAgent.Builder agents = new ReactAgent.Builder().saver(saver).model(model)
                        .hooks(List.of(replaceWindow));
                assertThat(agents.build().stream("查两次", "tools").blockLast(Duration.ofSeconds(10)).getTerminalStatus())
                        .isEqualTo(AgentTerminalStatus.COMPLETED);
                assertThat(agents.build().stream("再查", "tools").blockLast(Duration.ofSeconds(10)).getTerminalStatus())
                        .isEqualTo(AgentTerminalStatus.FAILED);
                assertThat(agents.maxIterations(1).build().stream("限一次", "tools").blockLast(Duration.ofSeconds(10)).getTerminalStatus())
                        .isEqualTo(AgentTerminalStatus.ITERATION_LIMIT);
                assertThat(countsDuringInference).containsExactly(0, 0, 0, 1, 1);
                Checkpoint checkpoint = app.getBean(CheckpointSaver.class).getLatest(ADMIN, "tools").orElseThrow();
                assertThat(jdbc.queryForObject("SELECT count(*) FROM chat_checkpoint", Integer.class)).isOne();
                assertThat(messages(checkpoint.state())).extracting(Message::getText)
                        .containsOnlyOnce("完成查询").doesNotContain("再查", "限一次");
                assertThat(saver.begin("tools", new UserMessage("继续")).getState()).isEqualTo(checkpoint.state());
            }
        }
    }

    @Test
    void rollsBackTheFinalReplyAndRunStatusIfCheckpointPersistenceFails() {
        try (PostgreSQLContainer db = new PostgreSQLContainer("postgres:16-alpine")) {
            db.start();
            try (ConfigurableApplicationContext app = startApp(db)) {
                Saver saver = app.getBean(PostgresSaver.class).forUser(ADMIN);
                UserMessage question = new UserMessage("提问");
                String runId = saver.begin("atomic", question).getRunId();
                JdbcTemplate jdbc = app.getBean(JdbcTemplate.class);
                jdbc.execute("ALTER TABLE chat_checkpoint ADD CONSTRAINT reject_test_snapshot CHECK (session_id <> 'atomic')");
                AssistantMessage answer = new AssistantMessage("完整回答");
                assertThatThrownBy(() -> saver.finishCompleted(runId, 1, 1, Map.of("messages", List.of(question, answer)), answer))
                        .isInstanceOf(DataIntegrityViolationException.class);
                ConversationRun run = saver.snapshot("atomic").orElseThrow().getRuns().get(0);
                assertThat(run.getRunStatus()).isEqualTo(ConversationRunStatus.RUNNING);
                assertThat(run.getMessages()).extracting(Message::getText).containsExactly("提问");
                assertThat(jdbc.queryForObject("SELECT count(*) FROM chat_checkpoint WHERE run_id = ?", Integer.class, runId))
                        .isZero();
                jdbc.execute("ALTER TABLE chat_checkpoint DROP CONSTRAINT reject_test_snapshot");
                saver.finishCompleted(runId, 1, 1, Map.of("messages", List.of(question, answer)), answer);
                assertThat(messages(saver.begin("atomic", new UserMessage("继续")).getState())).extracting(Message::getText)
                        .containsExactly("提问", "完整回答");
            }
        }
    }

    @Test
    void startsEmptyWhenOnlyIncompleteHistoryExists() {
        try (PostgreSQLContainer db = new PostgreSQLContainer("postgres:16-alpine")) {
            db.start();
            try (ConfigurableApplicationContext app = startApp(db)) {
                Saver saver = app.getBean(PostgresSaver.class).forUser(ADMIN);
                for (ConversationRunStatus status : List.of(ConversationRunStatus.FAILED,
                        ConversationRunStatus.CANCELLED, ConversationRunStatus.ITERATION_LIMIT)) {
                    String session = status.name();
                    RunStartContext run = saver.begin(session, new UserMessage("未完成问题"));
                    AssistantMessage toolCall = AssistantMessage.builder().toolCalls(List.of(
                            new AssistantMessage.ToolCall("lookup", "function", "lookup", "{}"))).build();
                    saver.appendAssistant(run.getRunId(), 1, 1, toolCall);
                    saver.appendToolResult(run.getRunId(), 2, 1, 1,
                            new ToolResultPart("lookup", "lookup", List.of(TextPart.of("已查到")), false, null, Map.of()), 8);
                    saver.finishIncomplete(run.getRunId(), status, null, 3, 1, new AssistantMessage("部分回答"));
                    ChatModel model = mock(ChatModel.class);
                    when(model.stream(any(Prompt.class))).thenAnswer(call -> {
                        Prompt prompt = call.getArgument(0);
                        assertThat(prompt.getInstructions()).extracting(Message::getText).containsExactly("系统指令", "当前问题");
                        return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("最终回答")))));
                    });
                    ModelHook emptyBusinessState = beforeModel((state, config) -> {
                        assertThat(state.value("checkedRound", Integer.class)).isEmpty();
                        return CompletableFuture.completedFuture(Map.of());
                    });
                    assertThat(new ReactAgent.Builder().saver(saver).model(model).systemPrompt("系统指令")
                            .hooks(List.of(emptyBusinessState)).build().stream("当前问题", session)
                            .blockLast(Duration.ofSeconds(10)).getTerminalStatus()).isEqualTo(AgentTerminalStatus.COMPLETED);
                    assertThat(saver.snapshot(session).orElseThrow().getRuns().get(0).getMessages()).hasSize(4);
                }
            }
        }
    }

    @Test
    void ignoresInterruptedHistoryAfterRestartAndRestoresBusinessState() {
        try (PostgreSQLContainer db = new PostgreSQLContainer("postgres:16-alpine")) {
            db.start();
            UserMessage question = new UserMessage("成功问题");
            AssistantMessage answer = new AssistantMessage("成功回答");
            Map<String, Object> state = Map.of("messages", List.of(question, answer), "checkedRound", 7,
                    ConversationTranscript.MODEL_ITERATION, 3);
            try (ConfigurableApplicationContext app = startApp(db)) {
                Saver saver = app.getBean(PostgresSaver.class).forUser(ADMIN);
                RunStartContext first = saver.begin("restart", question);
                saver.finishCompleted(first.getRunId(), 1, 3, state, answer);
                for (String session : List.of("restart", "empty")) {
                    RunStartContext interrupted = saver.begin(session, new UserMessage("中断问题"));
                    saver.appendAssistant(interrupted.getRunId(), 1, 1, new AssistantMessage("中间结果"));
                }
            }
            try (ConfigurableApplicationContext app = startApp(db)) {
                Saver saver = app.getBean(PostgresSaver.class).forUser(ADMIN);
                List<ConversationRun> history = saver.snapshot("restart").orElseThrow().getRuns();
                assertThat(history.get(1).getRunStatus()).isEqualTo(ConversationRunStatus.INTERRUPTED);
                assertThat(history.get(1).getMessages()).hasSize(2);
                RunStartContext empty = saver.begin("empty", new UserMessage("新问题"));
                assertThat(empty.isCheckpointRestored()).isFalse();
                assertThat(empty.getState()).isEmpty();
                ChatModel model = mock(ChatModel.class);
                when(model.stream(any(Prompt.class))).thenAnswer(call -> {
                    Prompt prompt = call.getArgument(0);
                    assertThat(prompt.getInstructions()).extracting(Message::getText)
                            .containsExactly("成功问题", "成功回答", "继续");
                    return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("新的回答")))));
                });
                ModelHook hook = beforeModel((restored, config) -> {
                    assertThat(restored.value("checkedRound", Integer.class)).contains(7);
                    assertThat(restored.value(ConversationTranscript.MODEL_ITERATION, Integer.class)).contains(1);
                    return CompletableFuture.completedFuture(Map.of("checkedRound", 8));
                });
                assertThat(new ReactAgent.Builder().saver(saver).model(model).hooks(List.of(hook)).build()
                        .stream("继续", "restart").blockLast(Duration.ofSeconds(10)).getTerminalStatus())
                        .isEqualTo(AgentTerminalStatus.COMPLETED);
                assertThat(app.getBean(CheckpointSaver.class).getLatest(ADMIN, "restart").orElseThrow().state())
                        .containsEntry("checkedRound", 8);
            }
        }
    }

    @Test
    void preservesLastCheckpointWhenAgentCompletionFails() {
        try (PostgreSQLContainer db = new PostgreSQLContainer("postgres:16-alpine")) {
            db.start();
            try (ConfigurableApplicationContext app = startApp(db)) {
                Saver saver = app.getBean(PostgresSaver.class).forUser(ADMIN);
                UserMessage question = new UserMessage("成功问题");
                AssistantMessage answer = new AssistantMessage("成功回答");
                String runId = saver.begin("atomic", question).getRunId();
                saver.finishCompleted(runId, 1, 1, Map.of("messages", List.of(question, answer)), answer);
                CheckpointSaver checkpoints = app.getBean(CheckpointSaver.class);
                Checkpoint previous = checkpoints.getLatest(ADMIN, "atomic").orElseThrow();
                JdbcTemplate jdbc = app.getBean(JdbcTemplate.class);
                jdbc.execute("ALTER TABLE chat_checkpoint ADD CONSTRAINT reject_new_snapshot CHECK (session_id <> 'atomic') NOT VALID");
                ChatModel model = mock(ChatModel.class);
                when(model.stream(any(Prompt.class))).thenReturn(Flux.just(new ChatResponse(List.of(
                        new Generation(new AssistantMessage("本轮正文"))))));
                assertThat(new ReactAgent.Builder().saver(saver).model(model).build().stream("失败问题", "atomic")
                        .blockLast(Duration.ofSeconds(10)).getTerminalStatus()).isEqualTo(AgentTerminalStatus.FAILED);
                assertThat(checkpoints.getLatest(ADMIN, "atomic")).contains(previous);
                ConversationRun failed = saver.snapshot("atomic").orElseThrow().getRuns().get(1);
                assertThat(failed.getRunStatus()).isEqualTo(ConversationRunStatus.FAILED);
                assertThat(failed.getMessages().get(1).getMetadata()).containsEntry(ConversationTranscript.PARTIAL_CONTENT, true);
                assertThat(saver.begin("atomic", new UserMessage("继续")).getState()).isEqualTo(previous.state());
            }
        }
    }

    @Test
    void createsOnlyTheCompleteCheckpointSchema() {
        try (PostgreSQLContainer db = new PostgreSQLContainer("postgres:16-alpine")) {
            db.start();
            DriverManagerDataSource dataSource = new DriverManagerDataSource(
                    db.getJdbcUrl(), db.getUsername(), db.getPassword());
            Flyway.configure().dataSource(dataSource).target("8").load().migrate();
            JdbcTemplate jdbc = new JdbcTemplate(dataSource);
            assertThat(jdbc.queryForList("SELECT conname FROM pg_constraint WHERE conrelid = 'chat_checkpoint'::regclass",
                    String.class)).contains("chat_checkpoint_check");
            try (ConfigurableApplicationContext app = startApp(db)) {
                assertThat(jdbc.queryForList("""
                        SELECT column_name FROM information_schema.columns
                        WHERE table_schema = 'public' AND table_name = 'chat_checkpoint'
                        """, String.class)).containsExactlyInAnyOrder("user_id", "checkpoint_id", "session_id", "run_id", "state_data", "created_at");
                assertThat(jdbc.queryForObject("""
                        SELECT is_nullable FROM information_schema.columns
                        WHERE table_schema = 'public' AND table_name = 'chat_checkpoint' AND column_name = 'state_data'
                        """, String.class)).isEqualTo("NO");
                assertThat(jdbc.queryForObject("SELECT to_regclass('public.chat_model_message')::text", String.class)).isNull();
            }
        }
    }

    @Test
    void keepsSessionsIsolatedAndClearsConversation() {
        try (PostgreSQLContainer db = new PostgreSQLContainer("postgres:16-alpine")) {
            db.start();
            try (ConfigurableApplicationContext app = startApp(db)) {
                Saver saver = app.getBean(PostgresSaver.class).forUser(ADMIN);
                for (String session : List.of("first", "second")) {
                    UserMessage question = new UserMessage(session);
                    RunStartContext run = saver.begin(session, question);
                    assertThatThrownBy(() -> saver.begin(session, question)).isInstanceOf(ActiveConversationRunException.class);
                    assertThatThrownBy(() -> saver.clear(session)).isInstanceOf(ActiveConversationRunException.class);
                    saver.appendAssistant(run.getRunId(), 1, 1, new AssistantMessage("中间结果"));
                    assertThatThrownBy(() -> saver.appendAssistant(run.getRunId(), 1, 1, new AssistantMessage("重复结果")))
                            .isInstanceOf(DuplicateKeyException.class);
                    AssistantMessage answer = new AssistantMessage("完成" + session);
                    saver.finishCompleted(run.getRunId(), 2, 2, Map.of("messages", List.of(question, answer), "session", session), answer);
                    assertThatThrownBy(() -> saver.finishCompleted(run.getRunId(), 2, 2,
                            Map.of("messages", List.of(question, answer)), answer)).isInstanceOf(IllegalStateException.class);
                }
                CheckpointSaver checkpoints = app.getBean(CheckpointSaver.class);
                assertThat(checkpoints.getLatest(ADMIN, "first").orElseThrow().state()).containsEntry("session", "first");
                assertThat(checkpoints.getLatest(ADMIN, "second").orElseThrow().state()).containsEntry("session", "second");
                saver.clear("first");
                assertThat(checkpoints.getLatest(ADMIN, "first")).isEmpty();
                assertThat(saver.snapshot("first")).isEmpty();
                assertThat(app.getBean(HistorySessionService.class).find(ADMIN, "first")).isNull();
                assertThat(app.getBean(HistoryMessageService.class).messagesByRun(ADMIN, "first")).isEmpty();
                assertThat(saver.begin("first", new UserMessage("重新开始")).getState()).isEmpty();
                assertThat(checkpoints.getLatest(ADMIN, "second")).isPresent();
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Message> messages(Map<String, Object> state) {
        return (List<Message>) state.get("messages");
    }

    private static ConfigurableApplicationContext startApp(PostgreSQLContainer db, String... properties) {
        return new SpringApplicationBuilder(RuntimeImplApplication.class).properties(properties).web(WebApplicationType.NONE)
                .run("--spring.datasource.url=" + db.getJdbcUrl(), "--spring.datasource.username=" + db.getUsername(),
                        "--spring.datasource.password=" + db.getPassword(), "--spring.config.import=",
                        "--spring.flyway.placeholders.bootstrapAdminPasswordHash=" + MultiAccountMigrationIT.TEST_HASH);
    }
}
