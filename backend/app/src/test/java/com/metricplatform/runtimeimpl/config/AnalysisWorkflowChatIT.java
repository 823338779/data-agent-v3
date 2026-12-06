package com.metricplatform.runtimeimpl.config;

import com.metricplatform.runtimeimpl.RuntimeImplApplication;
import com.metricplatform.runtimeimpl.analysis.SalesEvidenceSource;
import com.metricplatform.runtimeimpl.persistence.Checkpoint;
import com.metricplatform.runtimeimpl.persistence.CheckpointSaver;
import com.metricplatform.runtimeimpl.persistence.H2TestDatabase;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.nio.file.Files;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import reactor.core.publisher.Flux;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class AnalysisWorkflowChatIT {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String ASK = "ask_user";
    private static final String CALL = "K7";
    private static final String EXIT = "退出分析，回到普通聊天";
    private static final String SUMMARY = "不再下钻，直接总结";
    private static final String PERIOD = "和前一周比";
    private static final String FORMULA = "净销售额怎么算？";
    private static final String REFUND = "退款算哪天？";
    private static final String STORE = "按华东门店查";

    /** 用独立 JVM 排除进程内单例或缓存替数据库保住等待点的可能。 */
    @ParameterizedTest
    @ValueSource(strings = {"h2", "postgres"})
    void staleBrowserReplyCannotRestoreWorkflowAfterProcessRestart(String engine, @TempDir Path directory) throws Exception {
        if (engine.equals("h2")) {
            runProcesses(H2TestDatabase.dataSource(directory), "db/h2", directory);
        } else {
            try (var pg = new PostgreSQLContainer("postgres:16-alpine")) {
                pg.start();
                runProcesses(new DriverManagerDataSource(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword()),
                        "db/migration", directory);
            }
        }
    }

    private void runProcesses(DriverManagerDataSource db, String migrations, Path directory) throws Exception {
        for (String phase : List.of("wait", "respond", "replay")) {
            var log = directory.resolve(phase + ".log");
            var command = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", System.getProperty("java.class.path"), getClass().getName(), phase,
                    directory.resolve("old-browser-question.json").toString(), migrations);
            command.environment().put("TEST_DB_URL", db.getUrl());
            command.environment().put("TEST_DB_USER", db.getUsername());
            command.environment().put("TEST_DB_PASS", db.getPassword());
            var process = command.redirectErrorStream(true).redirectOutput(log.toFile()).start();
            try {
                assertThat(process.waitFor(90, TimeUnit.SECONDS)).as(phase).isTrue();
                assertThat(process.exitValue()).as("阶段 %s，诊断见 %s", phase, log).isZero();
            } finally {
                if (process.isAlive()) process.destroyForcibly();
            }
        }
    }

    public static void main(String[] args) throws Exception {
        var db = new DriverManagerDataSource(System.getenv("TEST_DB_URL"), System.getenv("TEST_DB_USER"),
                System.getenv("TEST_DB_PASS"));
        var browserCache = Path.of(args[1]);
        try (var app = new RunningApp(db, args[2], args[0].equals("wait"))) {
            Path invitationFile = browserCache.resolveSibling("invitation.json");
            String sessionId = "chat-confirmation";
            switch (args[0]) {
                case "wait" -> {
                    JsonNode invite = app.question(sessionId, app.send(sessionId, "启动工作流", null));
                    Files.writeString(invitationFile, invite.toString());
                    assertThat(workflow(app.checkpoint(sessionId)).has("analysisId")).isFalse();
                    JsonNode accept = app.question("accept-on-restart", app.send("accept-on-restart", "启动工作流", null));
                    Files.writeString(browserCache.resolveSibling("accept.json"), accept.toString());
                }
                case "respond" -> {
                    JsonNode invite = JSON.readTree(Files.readString(invitationFile));
                    JsonNode again = app.question(sessionId, app.respond(sessionId, "会做什么？", invite));
                    app.reject(sessionId, "同意", invite);
                    app.respond(sessionId, "先不用", again);
                    assertThat(app.checkpoint(sessionId).state()).doesNotContainKey("workflow");
                    Files.writeString(invitationFile, again.toString());
                    JsonNode accept = JSON.readTree(Files.readString(browserCache.resolveSibling("accept.json")));
                    app.respond("accept-on-restart", "同意，按净销售额", accept);
                    assertThat(workflow(app.checkpoint("accept-on-restart")).has("analysisId")).isTrue();
                    app.reject("accept-on-restart", "同意，按净销售额", accept);
                }
                case "replay" -> app.reject(sessionId, "同意", JSON.readTree(Files.readString(invitationFile)));
            }
            for (String session : List.of("exit", "summary")) {
                Path oldQuestion = browserCache.resolveSibling(session + "-" + browserCache.getFileName());
                switch (args[0]) {
                    case "wait" -> {
                        JsonNode invitation = app.question(session, app.send(session, "上周销售额为什么下降？", null));
                        var period = app.question(session, app.respond(session, "同意，按净销售额", invitation));
                        var drill = app.question(session, app.respond(session, PERIOD, period));
                        Files.writeString(oldQuestion, drill.toString());
                    }
                    case "respond" -> {
                        var old = JSON.readTree(Files.readString(oldQuestion));
                        assertThat(app.history(session).path("pendingQuestion")).isEqualTo(old);
                        // 客户端丢弃本次输出，不从终态事件携带任何状态到下一个进程。
                        var response = app.chat(session, session.equals("exit") ? EXIT : SUMMARY, old);
                        assertThat(response.statusCode()).isEqualTo(200);
                    }
                    case "replay" -> {
                        var state = app.checkpoint(session);
                        assertThat(workflow(state).path("status").asString())
                                .isEqualTo(session.equals("exit") ? "CANCELLED" : "COMPLETED");
                        var history = app.history(session);
                        assertThat(history.hasNonNull("pendingQuestion")).isFalse();
                        app.reject(session, EXIT, JSON.readTree(Files.readString(oldQuestion)));
                        assertThat(app.checkpoint(session).checkpointId()).isEqualTo(state.checkpointId());
                        assertThat(app.history(session)).isEqualTo(history);
                        assertThat(app.prompts).isEmpty();
                        assertThat(app.queries).isEmpty();
                    }
                    default -> throw new IllegalArgumentException(args[0]);
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"h2", "postgres"})
    void completedDecisionRejectsOldFeedbackAfterRestart(String engine, @TempDir Path directory) throws Exception {
        if (engine.equals("h2")) {
            verifyRestarts(H2TestDatabase.dataSource(directory), "db/h2");
        } else {
            try (var pg = new PostgreSQLContainer("postgres:16-alpine")) {
                pg.start();
                verifyRestarts(new DriverManagerDataSource(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword()), "db/migration");
            }
        }
    }

    private void verifyRestarts(DriverManagerDataSource db, String migrations) throws Exception {
        var scenarios = List.of("analyze-exit", "drilldown-exit", "drilldown-summary", "drilldown-store");
        var pending = new LinkedHashMap<String, JsonNode>();
        var waiting = new LinkedHashMap<String, Checkpoint>();
        var finalQuestions = new LinkedHashMap<String, JsonNode>();
        var finalText = new LinkedHashMap<String, String>();
        try (var app = new RunningApp(db, migrations, true)) {
            assertThat(app.chat("early-start", "跳过确认", null).body()).contains("event:ERROR");
            JsonNode mixed = app.question("plain-chat", app.send("plain-chat", "先问再计算", null));
            assertThat(app.history("plain-chat").toString()).doesNotContain("calculate");
            app.send("plain-chat", "确认", mixed);
            assertThat(app.checkpoint("plain-chat").state()).doesNotContainKey("workflow");
            for (String session : scenarios) {
                JsonNode invite = app.question(session, app.send(session, "上周销售额为什么下降？", null));
                if (session.equals("analyze-exit")) {
                    long invitation = app.checkpoint(session).checkpointId();
                    app.onChildModel.set(() -> { throw new IllegalStateException("before publishing child"); });
                    assertThat(app.chat(session, "同意，按净销售额", invite).body()).contains("event:ERROR");
                    assertThat(app.checkpoint(session).checkpointId()).isEqualTo(invitation);
                    assertThat(app.history(session).path("pendingQuestion")).isEqualTo(invite);
                }
                JsonNode result = app.respond(session, "同意，按净销售额", invite);
                var question = app.question(session, result);
                assertThat(question.path("question").asString()).contains("对比");
                pending.put(session, question);
                waiting.put(session, app.checkpoint(session));
                assertWaiting(waiting.get(session), "analyze");
            }
            assertThat(app.queries).isEmpty();
        }
        try (var app = new RunningApp(db, migrations, false)) {
            for (String session : scenarios) {
                assertThat(app.history(session).path("pendingQuestion")).isEqualTo(pending.get(session));
                assertThat(app.checkpoint(session)).isEqualTo(waiting.get(session));
            }
            assertThat(app.prompts).isEmpty();
            for (String session : scenarios) {
                JsonNode old = pending.get(session);
                var original = waiting.get(session);
                if (session.equals("analyze-exit")) {
                    finalQuestions.put(session, old);
                    app.onChildModel.set(() -> { throw new IllegalStateException("after accepting feedback"); });
                    assertThat(app.chat(session, EXIT, old).body()).contains("event:ERROR");
                    assertThat(app.checkpoint(session).checkpointId()).isEqualTo(original.checkpointId());
                    assertThat(app.history(session).path("pendingQuestion")).isEqualTo(old);
                    finalText.put(session, app.respond(session, EXIT, old).path("text").asString());
                    assertThat(app.queries).isEmpty();
                    continue;
                }
                int before = app.queries.size();
                JsonNode question = app.question(session, app.respond(session, FORMULA, old));
                assertThat(question.path("interruptionId")).isNotEqualTo(old.path("interruptionId"));
                var clarified = app.checkpoint(session);
                assertWaiting(clarified, "analyze");
                assertThat(ref(clarified).path("childThreadId")).isEqualTo(ref(original).path("childThreadId"));
                assertThat(ref(clarified).path("childCheckpointId")).isNotEqualTo(ref(original).path("childCheckpointId"));
                app.reject(session, PERIOD, old);
                question = app.question(session, app.respond(session, REFUND, question));
                assertThat(app.queries).hasSize(before);
                question = app.question(session, app.respond(session, PERIOD, question));
                assertThat(app.queries).hasSize(before + 1);
                var drill = app.checkpoint(session);
                assertWaiting(drill, "drilldown");
                assertThat(ref(drill).path("childThreadId")).isNotEqualTo(ref(original).path("childThreadId"));
                waiting.put(session, drill);
                finalQuestions.put(session, question);
            }
        }
        try (var app = new RunningApp(db, migrations, false)) {
            for (String session : scenarios.subList(1, scenarios.size())) {
                assertThat(app.history(session).path("pendingQuestion")).isEqualTo(finalQuestions.get(session));
                assertThat(app.checkpoint(session)).isEqualTo(waiting.get(session));
            }
            assertThat(app.prompts).isEmpty();
            for (String session : scenarios.subList(1, scenarios.size())) {
                String answer = session.endsWith("summary") ? SUMMARY : session.endsWith("exit") ? EXIT : STORE;
                JsonNode result = answer.equals(STORE)
                        ? app.respond(session, answer, finalQuestions.get(session))
                        : app.raceWithOldTab(session, answer, finalQuestions.get(session));
                finalText.put(session, result.path("text").asString());
                if (answer.equals(STORE)) {
                    assertThat(app.queries).singleElement().satisfies(q -> assertThat(q.path()).containsExactly("华东"));
                } else {
                    assertThat(app.queries).isEmpty();
                }
            }
        }
        try (var app = new RunningApp(db, migrations, false)) {
            for (String session : scenarios) {
                var history = app.history(session);
                var checkpoint = app.checkpoint(session);
                var workflow = workflow(checkpoint);
                assertThat(workflow.path("status").asString()).isEqualTo(session.endsWith("exit") ? "CANCELLED" : "COMPLETED");
                assertThat(workflow.path("nextNode").asString()).isEqualTo(com.metricplatform.runtimeimpl.workflow.StateGraph.END);
                assertThat(workflow.path("childRef").isNull() || workflow.path("childRef").isMissingNode()).isTrue();
                assertThat(history.path("pendingQuestion").isNull() || history.path("pendingQuestion").isMissingNode()).isTrue();
                assertThat(finalText.get(session)).isNotBlank();
                String answer = finalText.get(session);
                long visibleAnswers = history.path("messages").valueStream()
                        .flatMap(message -> message.path("parts").valueStream())
                        .filter(part -> answer.equals(part.path("text").asString(""))).count();
                assertThat(visibleAnswers).isEqualTo(1);
                if (session.endsWith("exit")) assertThat(answer).contains("已退出本次分析");
                else assertThat(answer).contains("region-test", "支付减成功退款", "150.00", "125.00",
                        workflow.path("targetStart").asString(), workflow.path("targetEnd").asString(),
                        workflow.path("comparisonStart").asString(), workflow.path("comparisonEnd").asString());
                app.reject(session, EXIT, finalQuestions.get(session));
                assertThat(app.history(session)).isEqualTo(history);
                assertThat(app.checkpoint(session).checkpointId()).isEqualTo(checkpoint.checkpointId());
            }
            assertThat(app.prompts).isEmpty();
            assertThat(app.queries).isEmpty();
            assertThat(app.send("analyze-exit", "你好", null).path("text").asString()).isEqualTo("你好！");
            JsonNode invite = app.question("analyze-exit", app.send("analyze-exit", "上周销售额为什么下降？", null));
            JsonNode next = app.question("analyze-exit", app.respond("analyze-exit", "同意，按净销售额", invite));
            assertThat(next.path("interruptionId")).isNotEqualTo(finalQuestions.get("analyze-exit").path("interruptionId"));
            app.reject("analyze-exit", EXIT, finalQuestions.get("analyze-exit"));
        }
    }

    private static JsonNode workflow(Checkpoint checkpoint) { return JSON.valueToTree(checkpoint.state().get("workflow")); }
    private static JsonNode ref(Checkpoint checkpoint) { return workflow(checkpoint).path("childRef"); }
    private static void assertWaiting(Checkpoint checkpoint, String node) {
        assertThat(workflow(checkpoint).path("nextNode").asString()).isEqualTo(node);
        assertThat(ref(checkpoint).path("childThreadId").asString("")).isNotBlank();
        assertThat(ref(checkpoint).path("childCheckpointId").asString("")).isNotBlank();
        var child = workflow(checkpoint).path("child");
        assertThat(child.path("childCheckpointId")).isEqualTo(ref(checkpoint).path("childCheckpointId"));
        assertThat(child.path("childThreadId")).isEqualTo(ref(checkpoint).path("childThreadId"));
        assertThat(child.path("interruption").path("allowedDecisions").valueStream().map(JsonNode::asString))
                .containsExactly("RESPONDED");
    }

    private static final class RunningApp implements AutoCloseable {
        final AtomicReference<Runnable> onChildModel = new AtomicReference<>();
        final List<Prompt> prompts = new CopyOnWriteArrayList<>();
        final List<SalesEvidenceSource.Query> queries = new CopyOnWriteArrayList<>();
        final ConfigurableApplicationContext context;
        final HttpClient browser = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
        final URI base;
        JsonNode csrf;
        UUID account;

        RunningApp(DriverManagerDataSource db, String migrations, boolean register) throws Exception {
            ChatModel model = mock(ChatModel.class);
            doAnswer(invocation -> {
                Prompt prompt = invocation.getArgument(0);
                prompts.add(prompt);
                if (tools(prompt).contains("complete_sales_node")) {
                    Runnable hook = onChildModel.getAndSet(null);
                    if (hook != null) hook.run();
                }
                return Flux.just(new ChatResponse(List.of(new Generation(script(prompt)))));
            }).when(model).stream(any(Prompt.class));
            SalesEvidenceSource source = mock(SalesEvidenceSource.class);
            when(source.definitions(any())).thenReturn(Map.of("net_sales", "支付减成功退款"));
            when(source.query(any(), any())).thenAnswer(invocation -> {
                SalesEvidenceSource.Query query = invocation.getArgument(1);
                queries.add(query);
                return query.path().isEmpty()
                        ? List.of(new SalesEvidenceSource.Row("华东","70.00","100.00","门店","region-test"),
                                  new SalesEvidenceSource.Row("华南","55.00","50.00","","region-test"))
                        : List.of(new SalesEvidenceSource.Row("上海店","70.00","100.00","","store-test"));
            });
            context = new SpringApplicationBuilder(RuntimeImplApplication.class)
                    .initializers(ctx -> {
                        ctx.getBeanFactory().registerSingleton("analysisTestModel", model);
                        ctx.getBeanFactory().registerSingleton("analysisTestSource", source);
                    }).run("--server.port=0", "--spring.config.import=", "--app.chat.summary.provider=",
                            "--app.chat.providers.openrouter.api-key=", "--app.chat.providers.openrouter.model=",
                            "--spring.datasource.url=" + db.getUrl(), "--spring.datasource.username=" + db.getUsername(),
                            "--spring.datasource.password=" + db.getPassword(), "--spring.flyway.locations=classpath:" + migrations,
                            "--spring.flyway.placeholders.bootstrapAdminPasswordHash=" + H2TestDatabase.TEST_HASH);
            base = URI.create("http://127.0.0.1:" + context.getEnvironment().getRequiredProperty("local.server.port"));
            csrf = get("/api/auth/csrf");
            if (register) assertThat(post("/api/auth/register","application/json",
                    "{\"username\":\"analyst\",\"password\":\"analysis-password\"}").statusCode()).isEqualTo(201);
            var login = post("/api/auth/login", "application/x-www-form-urlencoded", "username=analyst&password=analysis-password");
            assertThat(login.statusCode()).isEqualTo(200);
            account = UUID.fromString(JSON.readTree(login.body()).path("userId").asString());
            csrf = get("/api/auth/csrf");
        }

        JsonNode raceWithOldTab(String session, String answer, JsonNode question) throws Exception {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            onChildModel.set(() -> {
                entered.countDown();
                try {
                    assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException error) {
                    throw new AssertionError(error);
                }
            });
            var worker = Executors.newSingleThreadExecutor();
            try {
                var accepted = worker.submit(() -> respond(session, answer, question));
                assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
                reject(session, answer.equals(EXIT) ? SUMMARY : EXIT, question);
                release.countDown();
                return accepted.get(15, TimeUnit.SECONDS);
            } finally {
                release.countDown();
                worker.shutdownNow();
            }
        }

        JsonNode respond(String session, String answer, JsonNode question) throws Exception {
            int before = prompts.size();
            Map<?, ?> waiting = (Map<?, ?>) checkpoint(session).state().get("workflow");
            Map<?, ?> owner = (Map<?, ?>) waiting.get("child");
            List<?> frozen = (List<?>) owner.get("messages");
            long priorAnswers = frozen.stream().filter(ToolResponseMessage.class::isInstance).map(ToolResponseMessage.class::cast)
                    .flatMap(message -> message.getResponses().stream())
                    .filter(r -> r.id().equals(CALL) && r.responseData().equals(answer)).count();
            JsonNode completed = send(session, answer, question);
            var messages = prompts.get(before).getInstructions();
            var receipt = (ToolResponseMessage) messages.get(messages.size() - 1);
            assertThat(receipt.getResponses()).singleElement().satisfies(r -> {
                assertThat(r.id()).isEqualTo(CALL);
                assertThat(r.name()).isEqualTo(ASK);
                assertThat(r.responseData()).isEqualTo(answer);
            });
            var batch = (AssistantMessage) messages.get(messages.size() - 2);
            assertThat(batch.getToolCalls()).singleElement().satisfies(call -> {
                assertThat(call.id()).isEqualTo(CALL);
                assertThat(JSON.readTree(call.arguments()).path("question")).isEqualTo(question.path("question"));
            });
            assertThat(messages.stream().filter(ToolResponseMessage.class::isInstance)
                    .map(ToolResponseMessage.class::cast).flatMap(message -> message.getResponses().stream())
                    .filter(r -> r.id().equals(CALL) && r.responseData().equals(answer))).hasSize(Math.toIntExact(priorAnswers + 1));
            assertThat(messages.stream().filter(UserMessage.class::isInstance).map(m -> m.getText())).doesNotContain(answer);
            return completed;
        }

        JsonNode question(String session, JsonNode completed) throws Exception {
            JsonNode q = completed.path("pendingQuestion");
            assertThat(q.path("toolCallId").asString("")).isEqualTo(CALL);
            assertThat(q.path("interruptionId").asString("")).isNotBlank();
            assertThat(q.path("options").isArray()).isTrue();
            assertThat(history(session).path("pendingQuestion")).isEqualTo(q);
            return q;
        }

        Checkpoint checkpoint(String session) {
            return context.getBean(CheckpointSaver.class).getLatestCompleted(account, session).orElseThrow();
        }
        JsonNode history(String session) throws Exception { return get("/api/conversations/" + session); }
        JsonNode get(String path) throws Exception {
            var response = browser.send(HttpRequest.newBuilder(base.resolve(path)).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).withFailMessage(response.body()).isEqualTo(200);
            return JSON.readTree(response.body());
        }
        HttpResponse<String> post(String path, String type, String body) throws Exception {
            return browser.send(HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(20))
                    .header("Content-Type", type).header(csrf.path("headerName").asString(), csrf.path("token").asString())
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
        }
        HttpResponse<String> chat(String session, String answer, JsonNode question) throws Exception {
            var body = new LinkedHashMap<String,Object>();
            body.put("sessionId", session);
            body.put("message", answer);
            if (question != null) body.put("feedback", Map.of("interruptionId", question.path("interruptionId").asString(),
                    "toolCallId", question.path("toolCallId").asString()));
            return post("/api/chat/stream", "application/json", JSON.writeValueAsString(body));
        }
        JsonNode send(String session, String answer, JsonNode question) throws Exception {
            var response = chat(session, answer, question);
            assertThat(response.statusCode()).withFailMessage(response.body()).isEqualTo(200);
            assertThat(response.body()).containsOnlyOnce("event:COMPLETED");
            return response.body().lines().filter(line -> line.startsWith("data:"))
                    .map(line -> JSON.readTree(line.substring(5))).filter(event -> event.path("type").asString().equals("COMPLETED"))
                    .findFirst().orElseThrow();
        }
        void reject(String session, String answer, JsonNode question) throws Exception {
            int before = prompts.size();
            assertThat(chat(session, answer, question).statusCode()).isEqualTo(409);
            assertThat(prompts).hasSize(before);
        }
        @Override public void close() { context.close(); }
    }

    private static List<String> tools(Prompt prompt) {
        return ((ToolCallingChatOptions) prompt.getOptions()).getToolCallbacks().stream()
                .map(callback -> callback.getToolDefinition().name()).toList();
    }

    private static AssistantMessage script(Prompt prompt) {
        var tools = tools(prompt);
        var last = prompt.getInstructions().get(prompt.getInstructions().size() - 1);
        if (!tools.contains("complete_sales_node")) {
            if (last instanceof ToolResponseMessage receipt) {
                if (receipt.getResponses().size() == 2) {
                    assertThat(tools).doesNotContain("start_workflow");
                    assertThat(receipt.getResponses()).extracting(r -> r.name()).containsExactly("calculate", ASK);
                    assertThat(receipt.getResponses().get(1).responseData()).isEqualTo("确认");
                    assertThat(receipt.getResults().get(0).isError()).isFalse();
                    return new AssistantMessage("完成计算");
                }
                assertThat(tools).contains("start_workflow");
                String answer = receipt.getResponses().get(0).responseData();
                if (answer.equals("先不用")) return new AssistantMessage("好的，继续聊天。");
                if (answer.equals("会做什么？")) return invitation("可以先了解步骤。要启动工作流吗？");
                assertThat(answer).isEqualTo("同意，按净销售额");
                return action("start_workflow", Map.of());
            }
            assertThat(tools).contains(ASK).doesNotContain("start_workflow");
            if ("跳过确认".equals(last.getText())) return action("start_workflow", Map.of());
            if ("先问再计算".equals(last.getText())) {
                return AssistantMessage.builder().toolCalls(List.of(
                        action("calculate", Map.of("operation", "ADD", "left", 1, "right", 2)).getToolCalls().get(0),
                        ask("请确认计算参数", List.of()).getToolCalls().get(0))).build();
            }
            if ("你好".equals(last.getText())) return new AssistantMessage("你好！");
            return invitation("要启动工作流吗？");
        }
        if (last instanceof ToolResponseMessage receipt) {
            String answer = receipt.getResponses().get(0).responseData();
            return switch (answer) {
                case EXIT -> action("complete_sales_node", Map.of("decision","EXIT"));
                case SUMMARY -> action("complete_sales_node", Map.of("decision","SUMMARIZE"));
                case STORE -> action("complete_sales_node", Map.of("decision","QUERY","group","华东"));
                case PERIOD -> action("complete_sales_node", Map.of("decision","QUERY","metric","net_sales",
                        "period","last_week","comparison","preceding_week"));
                case FORMULA -> ask("支付减成功退款。要和前一周比吗？", List.of(PERIOD, EXIT));
                case REFUND -> ask("退款归属日没有配置。确定对比周期吗？", List.of(PERIOD, EXIT));
                default -> throw new IllegalStateException("Unexpected tool result: " + answer);
            };
        }
        return prompt.getSystemMessage().getText().contains("当前节点：drilldown")
                ? ask("是否按华东门店下钻？", List.of(STORE, SUMMARY, EXIT))
                : ask("要用哪个对比周期？", List.of(PERIOD, EXIT));
    }

    private static AssistantMessage invitation(String question) {
        return action(ASK, Map.of("question", question, "confirmWorkflowStart", true));
    }

    private static AssistantMessage ask(String question, List<String> options) {
        return action(ASK, Map.of("question",question,"options",options));
    }
    private static AssistantMessage action(String name, Map<String,?> args) {
        return AssistantMessage.builder().toolCalls(List.of(new AssistantMessage.ToolCall(
                name.equals(ASK) ? CALL : "action", "function", name, JSON.writeValueAsString(args)))).build();
    }
}
