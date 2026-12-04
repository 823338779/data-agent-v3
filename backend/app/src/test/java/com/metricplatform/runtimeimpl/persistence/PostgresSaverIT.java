package com.metricplatform.runtimeimpl.persistence;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import com.metricplatform.runtimeimpl.RuntimeImplApplication;
import com.metricplatform.runtimeimpl.agent.AgentHook;
import com.metricplatform.runtimeimpl.agent.AgentTerminalStatus;
import com.metricplatform.runtimeimpl.agent.OverAllState.ReplaceAllWith;
import com.metricplatform.runtimeimpl.agent.ReactAgent;
import com.metricplatform.runtimeimpl.agent.SummarizationHook;
import com.metricplatform.runtimeimpl.helper.ConversationTranscript;
import com.metricplatform.runtimeimpl.helper.SummarizationHelper;
import com.metricplatform.runtimeimpl.persistence.service.ChatRunService;
import com.metricplatform.runtimeimpl.persistence.service.ChatSessionService;
import com.metricplatform.runtimeimpl.persistence.service.HistoryMessageService;
import com.metricplatform.runtimeimpl.persistence.service.HistorySessionService;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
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
import org.springframework.ai.session.EventType;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.support.SessionEventCodec;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import reactor.core.publisher.Flux;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PostgresSaverIT {
    @Test
    void restoresTheThirdCompressionAfterRestartAndKeepsAllOriginalTurns() {
        try (var db = new PostgreSQLContainer("postgres:16-alpine")) {
            db.start();
            var jdbc = new JdbcTemplate(new DriverManagerDataSource(db.getJdbcUrl(), db.getUsername(), db.getPassword()));
            var requests = new ArrayList<Prompt>();
            var checkpointsBeforeReply = new ArrayList<Integer>();
            var model = mock(ChatModel.class);
            when(model.stream(any(Prompt.class))).thenAnswer(call -> {
                Prompt prompt = call.getArgument(0);
                requests.add(prompt);
                checkpointsBeforeReply.add(jdbc.queryForObject("SELECT count(*) FROM chat_checkpoint", Integer.class));
                String answer = prompt.getUserMessage().getText() + "的原始回答".repeat(15);
                return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage(answer)))));
            });
            var count = new AtomicInteger();
            var hook = new SummarizationHook(prompt -> new ChatResponse(List.of(
                    new Generation(new AssistantMessage("摘要" + count.incrementAndGet())))), 1, 1);
            try (var app = startApp(db)) {
                var agent = new ReactAgent.Builder().saver(app.getBean(PostgresSaver.class)).model(model)
                        .systemPrompt("固定指令").agentHooks(List.of(hook));
                for (int i = 1; i <= 4; i++) {
                    assertThat(agent.build().stream("问题" + i, "history").blockLast(Duration.ofSeconds(10))
                            .getTerminalStatus()).isEqualTo(AgentTerminalStatus.COMPLETED);
                }
                assertThat(count.get()).isEqualTo(3);
                assertThat(checkpointsBeforeReply).containsExactly(0, 1, 2, 3);
                var replySequences = jdbc.queryForList("""
                        SELECT seq FROM ai_session_event WHERE session_id = 'history' AND message_type = 'ASSISTANT' ORDER BY seq
                        """, Long.class);
                assertThat(jdbc.queryForList("""
                        SELECT history_seq FROM chat_checkpoint WHERE session_id = 'history' ORDER BY checkpoint_id
                        """, Long.class)).hasSize(4).containsExactlyElementsOf(replySequences);
                assertThat(jdbc.queryForObject("SELECT count(*) FROM ai_session_event WHERE message_type IS NULL", Integer.class))
                        .isZero();
            }
            try (var app = startApp(db)) {
                var saver = app.getBean(PostgresSaver.class);
                var agent = new ReactAgent.Builder().saver(saver).model(model).systemPrompt("固定指令");
                agent.build().stream("问题5", "history").blockLast(Duration.ofSeconds(10));
                assertThat(requests.get(4).getInstructions()).extracting(Message::getText)
                        .containsExactly("固定指令", "历史摘要\n摘要3", "问题4", "问题4" + "的原始回答".repeat(15), "问题5");
                assertThat(SummarizationHelper.isSummary(requests.get(4).getInstructions().get(1))).isTrue();

                agent.build().stream("问题6", "history").blockLast(Duration.ofSeconds(10));
                assertThat(requests.get(5).getInstructions()).extracting(Message::getText)
                        .containsExactly("固定指令", "历史摘要\n摘要3", "问题4", "问题4" + "的原始回答".repeat(15),
                                "问题5", "问题5" + "的原始回答".repeat(15), "问题6");
                var original = saver.snapshot("history").orElseThrow().getRuns();
                assertThat(original).hasSize(6);
                for (int i = 1; i <= original.size(); i++) {
                    assertThat(original.get(i - 1).getMessages()).extracting(Message::getText)
                            .containsExactly("问题" + i, "问题" + i + "的原始回答".repeat(15));
                }
                assertThat(saver.begin("other", new UserMessage("另一个会话")).getCheckpointMessages()).isNull();
                saver.clear("history");
                assertThat(saver.begin("history", new UserMessage("重新开始")).getCheckpointMessages()).isNull();
            }
        }
    }

    @Test
    void restoresToolPairsAcrossCheckpointAndKeepsPartialOutputOnlyInHistory() {
        try (var db = new PostgreSQLContainer("postgres:16-alpine")) {
            db.start();
            try (var app = startApp(db)) {
                var saver = app.getBean(PostgresSaver.class);
                var question = new UserMessage("查订单");
                var runId = saver.begin("tools", question).getRunId();
                var lookup = AssistantMessage.builder().toolCalls(List.of(
                        new AssistantMessage.ToolCall("first", "function", "lookup", "{\"id\":1}"))).build();
                var error = new ToolResultPart("first", "lookup", List.of(TextPart.of("未找到")), true, null, Map.of());
                saver.appendAssistant(runId, 1, 1, lookup);
                saver.appendToolResult(runId, 2, 1, 1, error, 8);
                saver.begin("other", new UserMessage("其他会话的消息"));
                var jdbc = app.getBean(JdbcTemplate.class);
                assertThat(jdbc.queryForObject("SELECT count(*) FROM chat_checkpoint", Integer.class)).isZero();
                saver.saveCheckPoint(runId, 3, 2, List.of(SummarizationHelper.summaryMessage("已知条件"), question,
                        lookup, ToolResponseMessage.builder().result(error).build()), new AssistantMessage("首轮回答"));

                var secondRunId = saver.begin("tools", new UserMessage("重查订单")).getRunId();
                var retry = AssistantMessage.builder().toolCalls(List.of(
                        new AssistantMessage.ToolCall("second", "function", "lookup", "{\"id\":2}"))).build();
                var success = new ToolResultPart("second", "lookup", List.of(TextPart.of("已发货")), false, null, Map.of());
                saver.appendAssistant(secondRunId, 1, 1, retry);
                saver.appendToolResult(secondRunId, 2, 1, 1, success, 5);
                var unfinished = AssistantMessage.builder().toolCalls(List.of(
                        new AssistantMessage.ToolCall("third", "function", "lookup", "{}"))).build();
                saver.appendAssistant(secondRunId, 3, 2, unfinished);
                saver.finishIncomplete(secondRunId, ConversationRunStatus.CANCELLED, "已停止", 4, 2, new AssistantMessage("部分正文"));

                Long firstReplySeq = jdbc.queryForObject("""
                        SELECT seq FROM ai_session_event WHERE session_id = 'tools' AND message_content = '首轮回答'
                        """, Long.class);
                assertThat(jdbc.queryForObject("SELECT history_seq FROM chat_checkpoint WHERE run_id = ?", Long.class, runId))
                        .isEqualTo(firstReplySeq);
                assertThat(jdbc.queryForObject("SELECT count(*) FROM chat_checkpoint", Integer.class)).isEqualTo(1);

                var restored = saver.begin("tools", new UserMessage("继续")).getCheckpointMessages();
                assertThat(restored).hasSize(8);
                assertThat(SummarizationHelper.isSummary(restored.get(0))).isTrue();
                assertThat(restored.get(1).getText()).isEqualTo(question.getText());
                assertThat(((AssistantMessage) restored.get(2)).getToolCalls()).containsExactlyElementsOf(lookup.getToolCalls());
                assertThat(((ToolResponseMessage) restored.get(3)).getResults()).containsExactly(error);
                assertThat(restored.get(4).getText()).isEqualTo("首轮回答");
                assertThat(restored.get(5).getText()).isEqualTo("重查订单");
                assertThat(((AssistantMessage) restored.get(6)).getToolCalls()).containsExactlyElementsOf(retry.getToolCalls());
                assertThat(((ToolResponseMessage) restored.get(7)).getResults()).containsExactly(success);
                var original = saver.snapshot("tools").orElseThrow().getRuns().get(1).getMessages();
                assertThat(original).hasSize(5);
                assertThat(((AssistantMessage) original.get(3)).getToolCalls()).containsExactlyElementsOf(unfinished.getToolCalls());
                assertThat(original.get(4).getText()).isEqualTo("部分正文");
            }
        }
    }

    @Test
    void waitsForTheFinalReplyAcrossToolRoundsAndSkipsUnfinishedRuns() {
        try (var db = new PostgreSQLContainer("postgres:16-alpine")) {
            db.start();
            try (var app = startApp(db)) {
                var jdbc = app.getBean(JdbcTemplate.class);
                var saver = app.getBean(PostgresSaver.class);
                var model = mock(ChatModel.class);
                var countsDuringInference = new ArrayList<Integer>();
                var toolCall = AssistantMessage.builder().toolCalls(List.of(
                        new AssistantMessage.ToolCall("lookup", "function", "lookup", "{}"))).build();
                when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
                    countsDuringInference.add(jdbc.queryForObject("SELECT count(*) FROM chat_checkpoint", Integer.class));
                    if (countsDuringInference.size() == 4) return Flux.error(new IllegalStateException("模型调用失败"));
                    var reply = countsDuringInference.size() == 3 ? new AssistantMessage("完成查询") : toolCall;
                    return Flux.just(new ChatResponse(List.of(new Generation(reply))));
                });
                AgentHook replaceWindow = (state, config) -> CompletableFuture.completedFuture(
                        Map.of(AgentHook.MESSAGES, new ReplaceAllWith(state.messages())));
                var agents = new ReactAgent.Builder().saver(saver).model(model).agentHooks(List.of(replaceWindow));
                assertThat(agents.build().stream("查两次", "tools").blockLast(Duration.ofSeconds(10)).getTerminalStatus())
                        .isEqualTo(AgentTerminalStatus.COMPLETED);
                assertThat(agents.build().stream("再查", "tools").blockLast(Duration.ofSeconds(10)).getTerminalStatus())
                        .isEqualTo(AgentTerminalStatus.FAILED);
                assertThat(agents.maxIterations(1).build().stream("限一次", "tools").blockLast(Duration.ofSeconds(10)).getTerminalStatus())
                        .isEqualTo(AgentTerminalStatus.ITERATION_LIMIT);
                assertThat(countsDuringInference).containsExactly(0, 0, 0, 1, 1);
                Long completedReplySeq = jdbc.queryForObject("""
                        SELECT seq FROM ai_session_event WHERE session_id = 'tools' AND message_content = '完成查询'
                        """, Long.class);
                assertThat(jdbc.queryForList("SELECT history_seq FROM chat_checkpoint", Long.class)).containsExactly(completedReplySeq);
            }
        }
    }

    @Test
    void rollsBackTheFinalReplyAndRunStatusIfCheckpointPersistenceFails() {
        try (var db = new PostgreSQLContainer("postgres:16-alpine")) {
            db.start();
            try (var app = startApp(db)) {
                var saver = app.getBean(PostgresSaver.class);
                var question = new UserMessage("提问");
                String runId = saver.begin("atomic", question).getRunId();
                var jdbc = app.getBean(JdbcTemplate.class);
                jdbc.execute("ALTER TABLE chat_checkpoint ADD CONSTRAINT reject_test_snapshot CHECK (session_id <> 'atomic')");
                var answer = new AssistantMessage("完整回答");
                assertThatThrownBy(() -> saver.saveCheckPoint(runId, 1, 1, List.of(question), answer))
                        .isInstanceOf(DataIntegrityViolationException.class);
                var run = saver.snapshot("atomic").orElseThrow().getRuns().get(0);
                assertThat(run.getRunStatus()).isEqualTo(ConversationRunStatus.RUNNING);
                assertThat(run.getMessages()).extracting(Message::getText).containsExactly("提问");
                jdbc.execute("ALTER TABLE chat_checkpoint DROP CONSTRAINT reject_test_snapshot");
                saver.saveCheckPoint(runId, 1, 1, List.of(question), answer);
                assertThat(saver.begin("atomic", new UserMessage("继续")).getCheckpointMessages()).extracting(Message::getText)
                        .containsExactly("提问", "完整回答");
            }
        }
    }

    @Test
    void continuesMigratedHistoryAndClearsCommittedMessages() {
        try (var db = new PostgreSQLContainer("postgres:16-alpine")) {
            db.start();
            var dataSource = new DriverManagerDataSource(db.getJdbcUrl(), db.getUsername(), db.getPassword());
            Flyway.configure().dataSource(dataSource).target("2").load().migrate();
            var jdbc = new JdbcTemplate(dataSource);
            jdbc.update("INSERT INTO chat_session (session_id, title) VALUES ('history', '旧问题')");
            jdbc.update("INSERT INTO chat_run (run_id, session_id, status) VALUES ('previous', 'history', 'COMPLETED')");
            jdbc.update("""
                    INSERT INTO chat_message (id, run_id, message_seq, role, content, iteration) VALUES
                    ('question', 'previous', 0, 'user', '旧问题', 0), ('answer', 'previous', 1, 'assistant', '旧回答', 1)
                    """);
            try (var app = startApp(db)) {
                var saver = app.getBean(PostgresSaver.class);
                var sessions = app.getBean(HistorySessionService.class);
                var run = saver.begin("history", new UserMessage("继续"));
                assertThat(run.getPreviousRuns()).singleElement().satisfies(previous ->
                        assertThat(previous.getMessages()).extracting(Message::getText).containsExactly("旧问题", "旧回答"));

                var request = AssistantMessage.builder().toolCalls(List.of(
                        new AssistantMessage.ToolCall("call", "function", "lookup", "{}"))).build();
                saver.appendAssistant(run.getRunId(), 1, 1, request);
                assertThatThrownBy(() -> saver.appendAssistant(run.getRunId(), 1, 1, request))
                        .isInstanceOf(DuplicateKeyException.class);
                assertThat(sessions.getById("history").getEventVersion()).isEqualTo(4L);

                var result = new ToolResultPart("call", "lookup", List.of(TextPart.of("出错")), true, null, Map.of());
                saver.appendToolResult(run.getRunId(), 2, 1, 1, result, 31);
                saver.finishIncomplete(run.getRunId(), ConversationRunStatus.CANCELLED, "已停止", 3, 2, new AssistantMessage("部分正文"));
                var saved = saver.snapshot("history").orElseThrow().getRuns().get(1);
                assertThat(saved.getMessages()).extracting(Message::getClass)
                        .containsExactly(UserMessage.class, AssistantMessage.class, ToolResponseMessage.class, AssistantMessage.class);
                var receipt = ConversationTranscript.indexToolResults(saved).get(1).get("call");
                assertThat(receipt.getResults().get(0).isError()).isTrue();
                assertThat(receipt.getResults().get(0).toToolResponse().responseData()).isEqualTo("出错");
                assertThat(receipt.getMetadata()).containsEntry(ConversationTranscript.TOOL_DURATION_MS, 31);
                assertThat(saved.getMessages().get(3).getMetadata()).containsEntry(ConversationTranscript.PARTIAL_CONTENT, true);

                saver.clear("history");
                assertThat(saver.snapshot("history")).isEmpty();
                assertThat(sessions.getById("history")).isNull();
                assertThat(app.getBean(HistoryMessageService.class).messagesByRun("history")).isEmpty();
                assertThat(saver.begin("history", new UserMessage("重新开始")).getPreviousRuns()).isEmpty();
                assertThat(sessions.getById("history").getEventVersion()).isEqualTo(1L);
            }
        }
    }

    @Test
    void continuesFromLegacyMidTurnCheckpointsAndSavesAtTheNextAnswer() {
        try (var db = new PostgreSQLContainer("postgres:16-alpine")) {
            db.start();
            String sessionId = "legacy";
            String runId = "old-run";
            try (var app = startApp(db, "spring.flyway.target=3")) {
                app.getBean(ChatSessionService.class).createIfAbsent(sessionId, "旧问题");
                app.getBean(HistorySessionService.class).createIfAbsent(sessionId);
                var runs = app.getBean(ChatRunService.class);
                runs.create(runId, sessionId);
                var history = app.getBean(HistoryMessageService.class);
                history.append(sessionId, runId, new UserMessage("旧问题"));

                var codec = new SessionEventCodec(JsonMapper.builder().build());
                for (String summary : List.of("第一版", "第二版")) {
                    var message = SessionEvent.builder().sessionId(sessionId).message(SummarizationHelper.summaryMessage(summary)).build();
                    var old = SessionEvent.builder().sessionId(sessionId).type(EventType.of("CONTEXT_CHECKPOINT"))
                            .payload(Map.of("messages", List.of(codec.encode(message)))).build();
                    app.getBean(JdbcTemplate.class).update("""
                            INSERT INTO ai_session_event (id, session_id, "timestamp", event_type, metadata, payload)
                            VALUES (?, ?, CURRENT_TIMESTAMP, 'CONTEXT_CHECKPOINT', ?, ?)
                            """, old.getId(), sessionId, codec.toJson(Map.of("runId", runId)), codec.encode(old).payload());
                }
                history.append(sessionId, runId, ConversationTranscript.restoreAssistant(1, 1, "旧回答", List.of(), false));
                runs.finish(runId, ConversationRunStatus.COMPLETED, null);
            }
            var dataSource = new DriverManagerDataSource(db.getJdbcUrl(), db.getUsername(), db.getPassword());
            Flyway.configure().dataSource(dataSource).target("4").load().migrate();
            // V4 原生快照以消息自身的 seq 为边界，与迁入的两条旧事件快照覆盖同一个问题。
            new JdbcTemplate(dataSource).update("""
                    INSERT INTO chat_checkpoint (session_id, run_id, history_seq, state_data)
                    SELECT c.session_id, c.run_id, e.seq, c.state_data
                    FROM chat_checkpoint c JOIN ai_session_event e ON e.session_id = c.session_id
                    WHERE e.message_type = 'USER' ORDER BY c.checkpoint_id DESC LIMIT 1
                    """);
            try (var app = startApp(db)) {
                var jdbc = app.getBean(JdbcTemplate.class);
                Long oldQuestionSeq = jdbc.queryForObject("SELECT seq FROM ai_session_event WHERE message_type = 'USER'", Long.class);
                assertThat(jdbc.queryForList("SELECT history_seq FROM chat_checkpoint ORDER BY checkpoint_id", Long.class))
                        .containsExactly(oldQuestionSeq, oldQuestionSeq, oldQuestionSeq);
                assertThat(jdbc.queryForObject("""
                        SELECT count(*) FROM information_schema.columns WHERE table_schema = current_schema()
                        AND table_name = 'chat_checkpoint' AND column_name = 'last_history_message'
                        """, Integer.class)).isZero();
                assertThat(jdbc.queryForObject("SELECT count(*) FROM ai_session_event", Integer.class)).isEqualTo(2);
                var saver = app.getBean(PostgresSaver.class);
                var question = new UserMessage("续问");
                var next = saver.begin(sessionId, question);
                assertThat(next.getCheckpointMessages()).extracting(Message::getText).containsExactly("历史摘要\n第二版", "旧回答");
                assertThat(saver.snapshot(sessionId).orElseThrow().getRuns().get(0).getMessages())
                        .extracting(Message::getText).containsExactly("旧问题", "旧回答");

                saver.saveCheckPoint(next.getRunId(), 1, 1, List.of(SummarizationHelper.summaryMessage("第三版"), question),
                        new AssistantMessage("新回答"));
                var last = saver.begin(sessionId, new UserMessage("再问"));
                assertThat(last.getCheckpointMessages()).extracting(Message::getText).containsExactly("历史摘要\n第三版", "续问", "新回答");
                saver.finishIncomplete(last.getRunId(), ConversationRunStatus.CANCELLED, null, 1, 1, null);
                saver.clear(sessionId);
                assertThat(jdbc.queryForObject("SELECT count(*) FROM chat_checkpoint", Integer.class)).isZero();
            }
        }
    }

    private static ConfigurableApplicationContext startApp(PostgreSQLContainer db, String... properties) {
        return new SpringApplicationBuilder(RuntimeImplApplication.class).properties(properties).web(WebApplicationType.NONE)
                .run("--spring.datasource.url=" + db.getJdbcUrl(), "--spring.datasource.username=" + db.getUsername(),
                        "--spring.datasource.password=" + db.getPassword(), "--spring.config.import=");
    }
}
