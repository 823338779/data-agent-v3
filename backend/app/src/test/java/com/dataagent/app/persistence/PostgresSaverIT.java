package com.dataagent.app.persistence;

import com.dataagent.model.persistence.CheckpointState;
import com.dataagent.model.workflow.PendingQuestion;
import com.dataagent.model.workflow.WorkflowFeedback;
import com.dataagent.runtime.workflow.StaleWorkflowFeedbackException;
import com.dataagent.model.persistence.CheckpointState.SystemState;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.persistence.Checkpoint;
import com.dataagent.model.persistence.ConversationRun;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.persistence.ConversationSummary;
import com.dataagent.model.persistence.RunStartContext;
import com.dataagent.app.PostgresSaver;
import com.dataagent.runtime.persistence.ActiveConversationRunException;
import com.dataagent.runtime.persistence.CheckpointSaver;
import com.dataagent.runtime.persistence.Saver;

import static com.dataagent.app.persistence.PostgresTestDatabase.ADMIN;

import java.math.BigInteger;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import com.dataagent.runtime.hook.ModelHook;
import static com.dataagent.app.agent.TestHooks.beforeModel;
import com.dataagent.model.agent.AgentTerminalStatus;
import com.dataagent.runtime.agent.OverAllState.ReplaceAllWith;
import com.dataagent.runtime.agent.ReactAgent;
import com.dataagent.runtime.hook.SummarizationHook;
import com.dataagent.runtime.helper.ConversationTranscript;
import com.dataagent.runtime.helper.SummarizationHelper;
import com.dataagent.persistence.service.HistoryMessageService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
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
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.publisher.Flux;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PostgresSaverIT {
    private static final AccountIdentity IDENTITY = new AccountIdentity(ADMIN);
    @RegisterExtension
    final PostgresTestDatabase database = new PostgresTestDatabase();

    @Test
    void roundTripsChatPendingWithoutWorkflow() {
        try (ConfigurableApplicationContext app = database.startApp()) {
            PostgresSaver saver = app.getBean(PostgresSaver.class);
            String session = "ordinary";
            UserMessage question = new UserMessage("统计指标");
            AssistantMessage.ToolCall ask = new AssistantMessage.ToolCall("Q7","function","ask_user","{\"question\":\"哪周？\"}");
            AssistantMessage batch = AssistantMessage.builder().toolCalls(List.of(ask)).build();
            PendingQuestion pending = new PendingQuestion("i7", ask.id(), "哪周？", List.of("上周"));
            String run = saver.begin(IDENTITY, session, question, null, false).getRunId();
            saver.finishCompleted(IDENTITY, run, 1, 1,
                    new CheckpointState(new SystemState(List.of(question, batch), Map.of(), pending), Map.of()),
                    new AssistantMessage(pending.question()));
            assertThat(saver.snapshot(IDENTITY, session, false).orElseThrow().getPendingQuestion()).isEqualTo(pending);
            assertThat(app.getBean(JdbcTemplate.class).queryForList(
                    "select jsonb_object_keys(workflow_state) from chat_checkpoint where session_id=?", String.class, session))
                    .containsExactly("chatPending");
            app.getBean(JdbcTemplate.class).update("""
                    update chat_checkpoint set workflow_state = jsonb_set(workflow_state, '{chatPending,reviews}',
                        '[{"toolCallId":"Q7","toolName":"ask_user","allowedDecisions":["RESPONDED"]}]'::jsonb)
                    where session_id = ?
                    """, session);
            UserMessage answer = new UserMessage("上周");
            AccountIdentity other = new AccountIdentity(java.util.UUID.randomUUID());
            app.getBean(JdbcTemplate.class).update("insert into user_account(user_id, username, password_hash) values (?, 'other', 'test')", other.userId());
            assertThat(saver.snapshot(other, session, false)).isEmpty();
            assertThatThrownBy(() -> saver.begin(other, session, answer, new WorkflowFeedback("i7","Q7"), false))
                    .hasMessage("会话不存在");
            assertThatThrownBy(() -> saver.begin(IDENTITY, session, answer, new WorkflowFeedback("older","Q7"), false))
                    .isInstanceOf(StaleWorkflowFeedbackException.class);
            SystemState loaded = saver.begin(IDENTITY, session, answer, new WorkflowFeedback("i7","Q7"), false).getState().system();
            assertThat(loaded.chatPending()).isEqualTo(pending);
            assertThat(loaded.workflow()).isEmpty();
            assertThat(((AssistantMessage) loaded.messages().get(1)).getToolCalls()).containsExactly(ask);
            PendingQuestion corrupt = new PendingQuestion("i7", "wrong", "哪周？", List.of());
            assertThatThrownBy(() -> corrupt.verifyAgainst(batch)).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void expiresLegacyToolApprovalAndAllowsANewChatTurn() {
        try (ConfigurableApplicationContext app = database.startApp()) {
            PostgresSaver saver = app.getBean(PostgresSaver.class);
            String session = "legacy-approval";
            UserMessage question = new UserMessage("原始请求");
            AssistantMessage batch = AssistantMessage.builder().toolCalls(List.of(
                    new AssistantMessage.ToolCall("W", "function", "write", "{}"))).build();
            Map<String, Object> workflow = Map.of("nextNode", "node",
                    "pendingQuestion", Map.of("interruptionId", "I", "toolCallId", "W", "question", "审核工具"),
                    "child", Map.of("messages", List.of(batch), "interruption", Map.of("toolName", "write")));
            String run = saver.begin(IDENTITY, session, question, null, true).getRunId();
            saver.finishCompleted(IDENTITY, run, 1, 1, new CheckpointState(
                    new SystemState(List.of(question), workflow), Map.of("report", "销售")), new AssistantMessage("审核工具"));
            assertThat(saver.snapshot(IDENTITY, session, true).orElseThrow().getPendingQuestion()).isNull();
            assertThatThrownBy(() -> saver.begin(IDENTITY, session, new UserMessage("同意"), new WorkflowFeedback("I", "W"), true))
                    .isInstanceOf(StaleWorkflowFeedbackException.class);
            CheckpointState restored = saver.begin(IDENTITY, session, new UserMessage("新问题"), null, true).getState();
            assertThat(restored.system().workflow()).isEmpty();
            assertThat(restored.system().messages()).extracting(Message::getText).containsExactly(question.getText());
            assertThat(restored.businessData()).containsEntry("report", "销售");
        }
    }

    @Test
    void preservesFloatingPointTypesInPersistedState() {
        try (ConfigurableApplicationContext app = database.startApp()) {
            RunStartContext run = app.getBean(PostgresSaver.class).begin(IDENTITY, "numbers", new UserMessage("问题"), null, true);
            CheckpointSaver checkpoints = app.getBean(CheckpointSaver.class);
            List<Double> numbers = List.of(10_000_000d, 1.25e20, 1.25e-20,
                    Double.MIN_VALUE, Double.MAX_VALUE, 1d, -1e8);
            checkpoints.put(ADMIN, "numbers", run.getRunId(), new CheckpointState(new SystemState(List.of(), Map.of()), Map.of("numbers", numbers, "float", 10_000_000f, "ratio", 10_000_000d)));
            Map<String, Object> restored = checkpoints.getLatest(ADMIN, "numbers").orElseThrow().state().businessData();
            assertThat(restored.get("numbers")).isEqualTo(numbers);
            assertThat(restored).containsEntry("float", 10_000_000d).containsEntry("ratio", 10_000_000d);
        }
    }

    @Test
    void returnsStoredSnapshotsAndRefreshesLatestWithinTheSameTransaction() {
        try (ConfigurableApplicationContext app = database.startApp()) {
            RunStartContext run = app.getBean(PostgresSaver.class).begin(IDENTITY, "direct", new UserMessage("问题"), null, true);
            CheckpointSaver checkpoints = app.getBean(CheckpointSaver.class);
            TransactionTemplate transactions = new TransactionTemplate(
                    app.getBean(PlatformTransactionManager.class));
            transactions.executeWithoutResult(transaction -> {
                assertThat(checkpoints.getLatest(ADMIN, "direct")).isEmpty();
                Checkpoint first = checkpoints.put(ADMIN, "direct", run.getRunId(),
                        new CheckpointState(new SystemState(List.of(), Map.of()), Map.of("round", 1)));
                assertThat(first.checkpointId()).isPositive();
                assertThat(first.createdAt()).isNotNull();
                assertThat(checkpoints.getLatest(ADMIN, "direct")).contains(first);
                Checkpoint second = checkpoints.put(ADMIN, "direct", run.getRunId(),
                        new CheckpointState(new SystemState(List.of(), Map.of()), Map.of("round", 2)));
                assertThat(second.checkpointId()).isGreaterThan(first.checkpointId());
                assertThat(checkpoints.getLatest(ADMIN, "direct")).contains(second);
                Checkpoint third = checkpoints.put(ADMIN, "direct", run.getRunId(), second.state());
                assertThat(third.checkpointId()).isGreaterThan(second.checkpointId());
                assertThat(checkpoints.getLatest(ADMIN, "direct")).contains(third);
            });
        }
    }

    @Test
    void roundTripsCompleteStateAndSelectsLatestCheckpoint() {
        try (ConfigurableApplicationContext app = database.startApp()) {
            Saver saver = app.getBean(PostgresSaver.class);
            CheckpointSaver checkpoints = app.getBean(CheckpointSaver.class);
            UserMessage question = UserMessage.builder().text("查订单")
                    .metadata(Map.of("messageId", "question-1", "details", Map.of("source", "订单"))).build();
            AssistantMessage answer = AssistantMessage.builder().parts(List.of(
                    TextPart.of("已发货"), TextPart.of("，明天送达").withAttributes(Map.of("source", "物流"))))
                    .properties(Map.of("messageId", "answer-1")).build();
            String runId = saver.begin(IDENTITY, "orders", question, null, true).getRunId();
            saver.finishCompleted(IDENTITY, runId, 1, 1, new CheckpointState(new SystemState(List.of(question, answer), Map.of()), Map.of("checkedRound", 1)), answer);
            Checkpoint previous = checkpoints.getLatest(ADMIN, "orders").orElseThrow();
            assertThat(previous.sessionId()).isEqualTo("orders");
            assertThat(previous.runId()).isEqualTo(runId);
            assertThat(previous.createdAt()).isNotNull();
            assertThat(messages(previous.state())).containsExactly(question, answer);

            RunStartContext next = saver.begin(IDENTITY, "orders", new UserMessage("继续"), null, true);
            assertThat(next.isCheckpointRestored()).isTrue();
            assertThat(next.getState()).isEqualTo(previous.state());
            LinkedHashMap<String, Object> state = new LinkedHashMap<>();
            state.put("checkedRound", 2);
            state.put("smallLong", 2L);
            state.put("large", 3_000_000_000L);
            state.put("huge", new BigInteger("9223372036854775808"));
            state.put("ratio", 1.25d);
            state.put("optional", null);
            state.put("details", Map.of("items", Arrays.asList("first", null, true)));
            saver.finishCompleted(IDENTITY, next.getRunId(), 1, 1, new CheckpointState(new SystemState(List.of(question, answer), Map.of()), state), answer);
            Checkpoint latest = checkpoints.getLatest(ADMIN, "orders").orElseThrow();
            assertThat(latest.checkpointId()).isGreaterThan(previous.checkpointId());
            assertThat(latest.runId()).isEqualTo(next.getRunId());
            assertThat(latest.state().businessData()).containsEntry("checkedRound", 2).containsEntry("smallLong", 2)
                    .containsEntry("large", 3_000_000_000L).containsEntry("huge", new BigInteger("9223372036854775808"))
                    .containsEntry("ratio", 1.25d).containsEntry("optional", null)
                    .containsEntry("details", state.get("details"));
            assertThat(messages(latest.state())).containsExactly(question, answer);
            assertThat(checkpoints.getLatest(ADMIN, "other")).isEmpty();
            assertThatThrownBy(() -> latest.state().businessData().put("checkedRound", 99))
                    .isInstanceOf(UnsupportedOperationException.class);
            assertThat(checkpoints.getLatest(ADMIN, "orders").orElseThrow().state().businessData()).containsEntry("checkedRound", 2);
        }
    }

    @Test
    void restoresTheThirdCompressionAfterRestartAndKeepsAllOriginalTurns() {
        JdbcTemplate jdbc = new JdbcTemplate(
                database.dataSource());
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
        try (ConfigurableApplicationContext app = database.startApp()) {
            ReactAgent.Builder agent = new ReactAgent.Builder().saver(app.getBean(PostgresSaver.class)).model(model)
                    .systemPrompt("固定指令").hooks(List.of(hook, beforeModel((state, config) -> CompletableFuture.completedFuture(
                            Map.of("checkedRound", state.value("checkedRound", Integer.class).orElse(0) + 1)))));
            for (int i = 1; i <= 4; i++) {
                assertThat(agent.build().stream(IDENTITY, "问题" + i, "history", Map.of(), null, Runnable::run).blockLast(Duration.ofSeconds(10))
                        .getTerminalStatus()).isEqualTo(AgentTerminalStatus.COMPLETED);
            }
            assertThat(count.get()).isEqualTo(3);
            assertThat(checkpointsBeforeReply).containsExactly(0, 1, 2, 3);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM chat_checkpoint", Integer.class)).isEqualTo(4);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM chat_message WHERE message_type IS NULL", Integer.class))
                    .isZero();
        }
        try (ConfigurableApplicationContext app = database.startApp()) {
            Saver saver = app.getBean(PostgresSaver.class);
            ModelHook restoredState = beforeModel((state, config) -> {
                assertThat(state.value("checkedRound", Integer.class)).contains(4);
                assertThat(state.value(ConversationTranscript.MODEL_ITERATION, Integer.class)).contains(1);
                return CompletableFuture.completedFuture(Map.of());
            });
            ReactAgent.Builder agent = new ReactAgent.Builder().saver(saver).model(model).systemPrompt("新配置指令")
                    .hooks(List.of(restoredState));
            agent.build().stream(IDENTITY, "问题5", "history", Map.of(), null, Runnable::run).blockLast(Duration.ofSeconds(10));
            assertThat(requests.get(4).getInstructions()).extracting(Message::getText)
                    .containsSubsequence("固定指令", "历史摘要\n{\"进度\":\"摘要3\"}", "问题4", "问题4" + "的原始回答".repeat(15), "问题5");
            assertThat(requests.get(4).getInstructions()).hasSize(6);
            assertThat(SummarizationHelper.isSummary(requests.get(4).getInstructions().get(1))).isTrue();

            agent.build().stream(IDENTITY, "问题6", "history", Map.of(), null, Runnable::run).blockLast(Duration.ofSeconds(10));
            assertThat(requests.get(5).getInstructions()).extracting(Message::getText)
                    .containsSubsequence("固定指令", "历史摘要\n{\"进度\":\"摘要3\"}", "问题4", "问题4" + "的原始回答".repeat(15),
                            "问题5", "问题5" + "的原始回答".repeat(15), "问题6");
            List<ConversationRun> original = saver.snapshot(IDENTITY, "history", true).orElseThrow().getRuns();
            assertThat(original).hasSize(6);
            for (int i = 1; i <= original.size(); i++) {
                assertThat(original.get(i - 1).getMessages()).extracting(Message::getText)
                        .containsExactly("问题" + i, "问题" + i + "的原始回答".repeat(15));
            }
            assertThat(saver.begin(IDENTITY, "other", new UserMessage("另一个会话"), null, true).getState()).isEqualTo(CheckpointState.empty());
            saver.clear(IDENTITY, "history");
            assertThat(saver.begin(IDENTITY, "history", new UserMessage("重新开始"), null, true).getState()).isEqualTo(CheckpointState.empty());
        }
    }

    @ParameterizedTest
    @EnumSource(value = ConversationRunStatus.class,
            names = {"FAILED", "CANCELLED", "ITERATION_LIMIT"})
    void restoresOnlyTheLastCompletedStateAfterIncompleteRun(ConversationRunStatus status) {
        try (ConfigurableApplicationContext app = database.startApp()) {
            Saver saver = app.getBean(PostgresSaver.class);
            UserMessage question = new UserMessage("查订单");
            String runId = saver.begin(IDENTITY, "tools", question, null, true).getRunId();
            AssistantMessage lookup = AssistantMessage.builder().toolCalls(List.of(
                    new AssistantMessage.ToolCall("first", "function", "lookup", "{\"id\":1}"))).build();
            ToolResultPart error = new ToolResultPart("first", "lookup", List.of(TextPart.of("未找到")),
                    true, null, Map.of());
            saver.appendAssistant(IDENTITY, runId, 1, 1, lookup);
            saver.appendToolResult(IDENTITY, runId, 2, 1, 1, error, 8);
            saver.begin(IDENTITY, "other", new UserMessage("其他会话的消息"), null, true);
            JdbcTemplate jdbc = app.getBean(JdbcTemplate.class);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM chat_checkpoint", Integer.class)).isZero();
            AssistantMessage answer = new AssistantMessage("首轮回答");
            CheckpointState completedState = new CheckpointState(new SystemState(
                    List.of(SummarizationHelper.summaryMessage("已知条件"), question, lookup,
                            ToolResponseMessage.builder().result(error).build(), answer), Map.of()), Map.of("checkedRound", 2));
            saver.finishCompleted(IDENTITY, runId, 3, 2, completedState, answer);

            String secondRunId = saver.begin(IDENTITY, "tools", new UserMessage("重查订单"), null, true).getRunId();
            AssistantMessage retry = AssistantMessage.builder().toolCalls(List.of(
                    new AssistantMessage.ToolCall("second", "function", "lookup", "{\"id\":2}"))).build();
            ToolResultPart success = new ToolResultPart("second", "lookup", List.of(TextPart.of("已发货")),
                    false, null, Map.of());
            saver.appendAssistant(IDENTITY, secondRunId, 1, 1, retry);
            saver.appendToolResult(IDENTITY, secondRunId, 2, 1, 1, success, 5);
            AssistantMessage unfinished = AssistantMessage.builder().toolCalls(List.of(
                    new AssistantMessage.ToolCall("third", "function", "lookup", "{}"))).build();
            saver.appendAssistant(IDENTITY, secondRunId, 3, 2, unfinished);
            saver.finishIncomplete(IDENTITY, secondRunId, status, "已停止", 4, 2, new AssistantMessage("部分正文"));

            assertThat(jdbc.queryForObject("SELECT count(*) FROM chat_checkpoint", Integer.class)).isOne();
            CheckpointState restored = saver.begin(IDENTITY, "tools", new UserMessage("继续"), null, true).getState();
            assertThat(restored).isEqualTo(completedState);
            assertThat(((ToolResponseMessage) messages(restored).get(3)).getResults()).containsExactly(error);
            List<Message> original = saver.snapshot(IDENTITY, "tools", true).orElseThrow().getRuns().get(1).getMessages();
            assertThat(original).hasSize(5);
            assertThat(((AssistantMessage) original.get(3)).getToolCalls()).containsExactlyElementsOf(unfinished.getToolCalls());
            assertThat(original.get(4).getText()).isEqualTo("部分正文");
        }
    }

    @Test
    void waitsForTheFinalReplyAcrossToolRoundsAndSkipsUnfinishedRuns() {
        try (ConfigurableApplicationContext app = database.startApp()) {
            JdbcTemplate jdbc = app.getBean(JdbcTemplate.class);
            Saver saver = app.getBean(PostgresSaver.class);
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
            assertThat(agents.build().stream(IDENTITY, "查两次", "tools", Map.of(), null, Runnable::run).blockLast(Duration.ofSeconds(10)).getTerminalStatus())
                    .isEqualTo(AgentTerminalStatus.COMPLETED);
            assertThat(agents.build().stream(IDENTITY, "再查", "tools", Map.of(), null, Runnable::run).blockLast(Duration.ofSeconds(10)).getTerminalStatus())
                    .isEqualTo(AgentTerminalStatus.FAILED);
            assertThat(agents.maxIterations(1).build().stream(IDENTITY, "限一次", "tools", Map.of(), null, Runnable::run).blockLast(Duration.ofSeconds(10)).getTerminalStatus())
                    .isEqualTo(AgentTerminalStatus.ITERATION_LIMIT);
            assertThat(countsDuringInference).containsExactly(0, 0, 0, 1, 1);
            Checkpoint checkpoint = app.getBean(CheckpointSaver.class).getLatest(ADMIN, "tools").orElseThrow();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM chat_checkpoint", Integer.class)).isOne();
            assertThat(messages(checkpoint.state())).extracting(Message::getText)
                    .containsOnlyOnce("完成查询").doesNotContain("再查", "限一次");
            assertThat(saver.begin(IDENTITY, "tools", new UserMessage("继续"), null, true).getState()).isEqualTo(checkpoint.state());
        }
    }

    @Test
    void rollsBackTheFinalReplyAndRunStatusIfCheckpointPersistenceFails() {
        try (ConfigurableApplicationContext app = database.startApp()) {
            Saver saver = app.getBean(PostgresSaver.class);
            UserMessage question = new UserMessage("提问");
            String runId = saver.begin(IDENTITY, "atomic", question, null, true).getRunId();
            JdbcTemplate jdbc = app.getBean(JdbcTemplate.class);
            jdbc.execute("ALTER TABLE chat_checkpoint ADD CONSTRAINT reject_test_snapshot CHECK (session_id <> 'atomic')");
            AssistantMessage answer = new AssistantMessage("完整回答");
            assertThatThrownBy(() -> saver.finishCompleted(IDENTITY, runId, 1, 1, new CheckpointState(new SystemState(List.of(question, answer), Map.of()), Map.of()), answer))
                    .isInstanceOf(DataIntegrityViolationException.class);
            ConversationRun run = saver.snapshot(IDENTITY, "atomic", true).orElseThrow().getRuns().get(0);
            assertThat(run.getRunStatus()).isEqualTo(ConversationRunStatus.RUNNING);
            assertThat(run.getMessages()).extracting(Message::getText).containsExactly("提问");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM chat_checkpoint WHERE run_id = ?", Integer.class, runId))
                    .isZero();
            jdbc.execute("ALTER TABLE chat_checkpoint DROP CONSTRAINT reject_test_snapshot");
            saver.finishCompleted(IDENTITY, runId, 1, 1, new CheckpointState(new SystemState(List.of(question, answer), Map.of()), Map.of()), answer);
            assertThat(messages(saver.begin(IDENTITY, "atomic", new UserMessage("继续"), null, true).getState())).extracting(Message::getText)
                    .containsExactly("提问", "完整回答");
        }
    }

    @Test
    void startsEmptyWhenOnlyIncompleteHistoryExists() {
        try (ConfigurableApplicationContext app = database.startApp()) {
            Saver saver = app.getBean(PostgresSaver.class);
            for (ConversationRunStatus status : List.of(ConversationRunStatus.FAILED,
                    ConversationRunStatus.CANCELLED, ConversationRunStatus.ITERATION_LIMIT)) {
                String session = status.name();
                RunStartContext run = saver.begin(IDENTITY, session, new UserMessage("未完成问题"), null, true);
                AssistantMessage toolCall = AssistantMessage.builder().toolCalls(List.of(
                        new AssistantMessage.ToolCall("lookup", "function", "lookup", "{}"))).build();
                saver.appendAssistant(IDENTITY, run.getRunId(), 1, 1, toolCall);
                saver.appendToolResult(IDENTITY, run.getRunId(), 2, 1, 1,
                        new ToolResultPart("lookup", "lookup", List.of(TextPart.of("已查到")), false, null, Map.of()), 8);
                saver.finishIncomplete(IDENTITY, run.getRunId(), status, null, 3, 1, new AssistantMessage("部分回答"));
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
                        .hooks(List.of(emptyBusinessState)).build().stream(IDENTITY, "当前问题", session, Map.of(), null, Runnable::run)
                        .blockLast(Duration.ofSeconds(10)).getTerminalStatus()).isEqualTo(AgentTerminalStatus.COMPLETED);
                assertThat(saver.snapshot(IDENTITY, session, true).orElseThrow().getRuns().get(0).getMessages()).hasSize(4);
            }
        }
    }

    @Test
    void ignoresInterruptedHistoryAfterRestartAndRestoresBusinessState() {
        UserMessage question = new UserMessage("成功问题");
        AssistantMessage answer = new AssistantMessage("成功回答");
        CheckpointState state = new CheckpointState(new SystemState(List.of(question, answer), Map.of()), Map.of("checkedRound", 7));
        try (ConfigurableApplicationContext app = database.startApp()) {
            Saver saver = app.getBean(PostgresSaver.class);
            RunStartContext first = saver.begin(IDENTITY, "restart", question, null, true);
            saver.finishCompleted(IDENTITY, first.getRunId(), 1, 3, state, answer);
            for (String session : List.of("restart", "empty")) {
                RunStartContext interrupted = saver.begin(IDENTITY, session, new UserMessage("中断问题"), null, true);
                saver.appendAssistant(IDENTITY, interrupted.getRunId(), 1, 1, new AssistantMessage("中间结果"));
            }
        }
        try (ConfigurableApplicationContext app = database.startApp()) {
            Saver saver = app.getBean(PostgresSaver.class);
            List<ConversationRun> history = saver.snapshot(IDENTITY, "restart", true).orElseThrow().getRuns();
            assertThat(history.get(1).getRunStatus()).isEqualTo(ConversationRunStatus.INTERRUPTED);
            assertThat(history.get(1).getMessages()).hasSize(2);
            RunStartContext empty = saver.begin(IDENTITY, "empty", new UserMessage("新问题"), null, true);
            assertThat(empty.isCheckpointRestored()).isFalse();
            assertThat(empty.getState()).isEqualTo(CheckpointState.empty());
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
                    .stream(IDENTITY, "继续", "restart", Map.of(), null, Runnable::run).blockLast(Duration.ofSeconds(10)).getTerminalStatus())
                    .isEqualTo(AgentTerminalStatus.COMPLETED);
            assertThat(app.getBean(CheckpointSaver.class).getLatest(ADMIN, "restart").orElseThrow().state().businessData())
                    .containsEntry("checkedRound", 8);
        }
    }

    @Test
    void preservesLastCheckpointWhenAgentCompletionFails() {
        try (ConfigurableApplicationContext app = database.startApp()) {
            Saver saver = app.getBean(PostgresSaver.class);
            UserMessage question = new UserMessage("成功问题");
            AssistantMessage answer = new AssistantMessage("成功回答");
            String runId = saver.begin(IDENTITY, "atomic", question, null, true).getRunId();
            saver.finishCompleted(IDENTITY, runId, 1, 1, new CheckpointState(new SystemState(List.of(question, answer), Map.of()), Map.of()), answer);
            CheckpointSaver checkpoints = app.getBean(CheckpointSaver.class);
            Checkpoint previous = checkpoints.getLatest(ADMIN, "atomic").orElseThrow();
            JdbcTemplate jdbc = app.getBean(JdbcTemplate.class);
            jdbc.execute("ALTER TABLE chat_checkpoint ADD CONSTRAINT reject_new_snapshot CHECK (session_id <> 'atomic' OR checkpoint_id = " + previous.checkpointId() + ")");
            ChatModel model = mock(ChatModel.class);
            when(model.stream(any(Prompt.class))).thenReturn(Flux.just(new ChatResponse(List.of(
                    new Generation(new AssistantMessage("本轮正文"))))));
            assertThat(new ReactAgent.Builder().saver(saver).model(model).build().stream(IDENTITY, "失败问题", "atomic", Map.of(), null, Runnable::run)
                    .blockLast(Duration.ofSeconds(10)).getTerminalStatus()).isEqualTo(AgentTerminalStatus.FAILED);
            assertThat(checkpoints.getLatest(ADMIN, "atomic")).contains(previous);
            ConversationRun failed = saver.snapshot(IDENTITY, "atomic", true).orElseThrow().getRuns().get(1);
            assertThat(failed.getRunStatus()).isEqualTo(ConversationRunStatus.FAILED);
            assertThat(failed.getMessages().get(1).getMetadata()).containsEntry(ConversationTranscript.PARTIAL_CONTENT, true);
            assertThat(saver.begin(IDENTITY, "atomic", new UserMessage("继续"), null, true).getState()).isEqualTo(previous.state());
        }
    }

    @Test
    void requiresAnExistingAssistantMessageAndOneReceiptPerToolCall() {
        try (ConfigurableApplicationContext app = database.startApp()) {
            Saver saver = app.getBean(PostgresSaver.class);
            String run = saver.begin(IDENTITY, "tools", new UserMessage("查询"), null, true).getRunId();
            ToolResultPart receipt = new ToolResultPart("first", "lookup", List.of(TextPart.of("完成")),
                    false, null, Map.of());
            assertThatThrownBy(() -> saver.appendToolResult(IDENTITY, run, 2, 1, 1, receipt, 5))
                    .isInstanceOf(DataIntegrityViolationException.class);
            saver.appendAssistant(IDENTITY, run, 1, 1, AssistantMessage.builder().toolCalls(List.of(
                    new AssistantMessage.ToolCall("first", "function", "lookup", "{}"))).build());
            saver.appendToolResult(IDENTITY, run, 2, 1, 1, receipt, 5);
            assertThatThrownBy(() -> saver.appendToolResult(IDENTITY, run, 3, 1, 1, receipt, 5))
                    .isInstanceOf(DuplicateKeyException.class);
        }
    }

    @Test
    void seesCommittedEditsFromAnIndependentSqlClientWhileTheApplicationIsOpen() {
        try (ConfigurableApplicationContext app = database.startApp()) {
            Saver saver = app.getBean(PostgresSaver.class);
            saver.begin(IDENTITY, "shared", new UserMessage("原始标题"), null, true);
            JdbcTemplate client = new JdbcTemplate(database.dataSource());
            assertThat(client.queryForObject("SELECT title FROM chat_session WHERE session_id='shared'", String.class))
                    .isEqualTo("原始标题");
            client.update("UPDATE chat_session SET title='客户端修改' WHERE session_id='shared'");
            assertThat(saver.recent(IDENTITY)).extracting(ConversationSummary::getTitle).containsExactly("客户端修改");
        }
    }

    @Test
    void createsOnlyTheCompleteCheckpointSchema() {
        JdbcTemplate jdbc = new JdbcTemplate(database.dataSource());
        try (ConfigurableApplicationContext app = database.startApp()) {
            assertThat(jdbc.queryForList("""
                    SELECT column_name FROM information_schema.columns
                    WHERE table_schema = 'public' AND table_name = 'chat_checkpoint'
                    """, String.class)).containsExactlyInAnyOrder("user_id", "checkpoint_id", "session_id", "run_id", "model_messages", "workflow_state", "business_data", "created_at", "updated_at", "is_deleted", "deleted_at");
            assertThat(jdbc.queryForList("""
                    SELECT column_name FROM information_schema.columns
                    WHERE table_schema = 'public' AND table_name = 'chat_checkpoint'
                      AND data_type = 'jsonb' AND is_nullable = 'NO'
                    """, String.class)).containsExactlyInAnyOrder("model_messages", "workflow_state", "business_data");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM information_schema.tables WHERE table_schema='public' AND table_name='chat_model_message'", Integer.class)).isZero();
        }
    }

    @Test
    void keepsSessionsIsolatedAndClearsConversation() {
        try (ConfigurableApplicationContext app = database.startApp()) {
            Saver saver = app.getBean(PostgresSaver.class);
            for (String session : List.of("first", "second")) {
                UserMessage question = new UserMessage(session);
                RunStartContext run = saver.begin(IDENTITY, session, question, null, true);
                assertThatThrownBy(() -> saver.begin(IDENTITY, session, question, null, true)).isInstanceOf(ActiveConversationRunException.class);
                assertThatThrownBy(() -> saver.clear(IDENTITY, session)).isInstanceOf(ActiveConversationRunException.class);
                saver.appendAssistant(IDENTITY, run.getRunId(), 1, 1, new AssistantMessage("中间结果"));
                assertThatThrownBy(() -> saver.appendAssistant(IDENTITY, run.getRunId(), 1, 1, new AssistantMessage("重复结果")))
                        .isInstanceOf(DuplicateKeyException.class);
                AssistantMessage answer = new AssistantMessage("完成" + session);
                saver.finishCompleted(IDENTITY, run.getRunId(), 2, 2, new CheckpointState(new SystemState(List.of(question, answer), Map.of()), Map.of("session", session)), answer);
                assertThatThrownBy(() -> saver.finishCompleted(IDENTITY, run.getRunId(), 2, 2,
                        new CheckpointState(new SystemState(List.of(question, answer), Map.of()), Map.of()), answer)).isInstanceOf(IllegalStateException.class);
            }
            CheckpointSaver checkpoints = app.getBean(CheckpointSaver.class);
            assertThat(checkpoints.getLatest(ADMIN, "first").orElseThrow().state().businessData()).containsEntry("session", "first");
            assertThat(checkpoints.getLatest(ADMIN, "second").orElseThrow().state().businessData()).containsEntry("session", "second");
            saver.clear(IDENTITY, "first");
            assertThat(checkpoints.getLatest(ADMIN, "first")).isEmpty();
            assertThat(saver.snapshot(IDENTITY, "first", true)).isEmpty();
            assertThat(app.getBean(HistoryMessageService.class).messagesByRun(ADMIN, "first")).isEmpty();
            assertThat(saver.begin(IDENTITY, "first", new UserMessage("重新开始"), null, true).getState()).isEqualTo(CheckpointState.empty());
            assertThat(checkpoints.getLatest(ADMIN, "second")).isPresent();
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Message> messages(CheckpointState state) {
        return state.system().messages();
    }
}
