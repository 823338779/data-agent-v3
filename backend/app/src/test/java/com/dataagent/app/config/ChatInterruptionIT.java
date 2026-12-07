package com.dataagent.app.config;

import com.dataagent.app.RuntimeImplApplication;
import com.dataagent.app.api.ChatService;
import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.api.ChatRequest;
import com.dataagent.runtime.workflow.ChatWorkflow;
import org.springframework.ai.chat.messages.Message;
import com.dataagent.app.persistence.PostgresTestDatabase;
import java.io.InputStream;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.nio.file.Files;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class ChatInterruptionIT {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String ASK = "ask_user";
    private static final String CALL = "K7";
    @RegisterExtension
    final PostgresTestDatabase database = new PostgresTestDatabase();

    /** 用独立 JVM 排除进程内单例或缓存替数据库保住等待点的可能。 */
    @Test
    void ordinaryChatCanAskAndResumeAcrossProcessRestartsWithoutAWorkflow(@TempDir Path directory) throws Exception {
        DriverManagerDataSource db = database.dataSource();
        for (String phase : List.of("wait", "respond", "replay")) {
            Path log = directory.resolve(phase + ".log");
            ProcessBuilder command = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-Dspring.devtools.restart.enabled=false", "-cp", System.getProperty("java.class.path"), getClass().getName(), phase,
                    directory.resolve("old-browser-question.json").toString());
            command.environment().put("TEST_DB_URL", db.getUrl());
            command.environment().put("TEST_DB_USER", db.getUsername());
            command.environment().put("TEST_DB_PASS", db.getPassword());
            Process process = command.redirectErrorStream(true).redirectOutput(log.toFile()).start();
            try {
                assertThat(process.waitFor(90, TimeUnit.SECONDS)).as(phase).isTrue();
                assertThat(process.exitValue()).as("阶段 %s，诊断见 %s", phase, log).isZero();
            } finally {
                if (process.isAlive()) process.destroyForcibly();
            }
        }
    }

    @Test
    void closingHttpResponseDoesNotStopRunAndFullAnswerAppearsInHistory() throws Exception {
        Sinks.One<ChatResponse> tail = Sinks.one();
        ChatResponse first = new ChatResponse(List.of(new Generation(new AssistantMessage("前半句"))));
        ChatResponse last = new ChatResponse(List.of(new Generation(new AssistantMessage("后半句"))));
        try (RunningApp app = new RunningApp(database.dataSource(), true,
                prompt -> Flux.concat(Flux.just(first), tail.asMono()))) {
            HttpResponse<InputStream> response = app.browser.send(app.postRequest("/api/chat/stream",
                    "application/json", "{\"sessionId\":\"detached\",\"message\":\"测试断线\"}"),
                    HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream body = response.body()) {
                assertThat(response.statusCode()).isEqualTo(200);
                assertThat(body.read()).isNotEqualTo(-1);
                assertThat(app.history("detached").path("messages").get(1).path("state").asString()).isEqualTo("streaming");
            }
            assertThat(tail.tryEmitValue(last)).isEqualTo(Sinks.EmitResult.OK);
            JsonNode answer = app.history("detached").path("messages").get(1);
            for (int attempt = 0; attempt < 100 && "streaming".equals(answer.path("state").asString()); attempt++) {
                Thread.sleep(50);
                answer = app.history("detached").path("messages").get(1);
            }
            assertThat(answer.path("state").asString()).isEqualTo("completed");
            assertThat(answer.path("parts").get(0).path("text").asString()).isEqualTo("前半句后半句");
        } finally {
            tail.tryEmitValue(last);
        }
    }

    @Test
    void rollingBackAdmissionDoesNotStartAWorker() throws Exception {
        try (RunningApp app = new RunningApp(database.dataSource(), true)) {
            AccountIdentity identity = new AccountIdentity(UUID.fromString(app.get("/api/auth/me").path("userId").asString()));
            ChatService chat = app.context.getBean(ChatService.class);
            TransactionTemplate transaction = new TransactionTemplate(app.context.getBean(PlatformTransactionManager.class));
            transaction.executeWithoutResult(status -> {
                chat.stream(identity, new ChatRequest("rolled-back", "你好"));
                assertThat(app.prompts).isEmpty();
                status.setRollbackOnly();
            });
            assertThat(chat.history(identity, "rolled-back")).isEmpty();
            assertThat(app.send("committed", "你好", null).path("text").asString()).isEqualTo("你好！");
            assertThat(app.prompts).hasSize(1);
        }
    }

    public static void main(String[] args) throws Exception {
        DriverManagerDataSource db = new DriverManagerDataSource(System.getenv("TEST_DB_URL"), System.getenv("TEST_DB_USER"),
                System.getenv("TEST_DB_PASS"));
        Path browserCache = Path.of(args[1]);
        try (RunningApp app = new RunningApp(db, args[0].equals("wait"))) {
            String session = "chat";
            switch (args[0]) {
                case "wait" -> {
                    JsonNode pending = app.question(session, app.send(session, "请问我一个问题", null));
                    String stored = app.context.getBean(org.springframework.jdbc.core.JdbcTemplate.class).queryForObject(
                            "select workflow_state::text from chat_checkpoint where session_id=?", String.class, session);
                    assertThat(JSON.readTree(stored).path("chatPending")).isEqualTo(pending);
                    assertThat(JSON.readTree(stored).size()).isEqualTo(1);
                    Files.writeString(browserCache, pending.toString());
                }
                case "respond" -> {
                    JsonNode pending = JSON.readTree(Files.readString(browserCache));
                    assertThat(app.history(session).path("pendingQuestion")).isEqualTo(pending);
                    assertThat(app.respond(session, "确认", pending).path("text").asString()).isEqualTo("收到");
                }
                case "replay" -> {
                    app.reject(session, "旧回复", JSON.readTree(Files.readString(browserCache)));
                    assertThat(app.history(session).hasNonNull("pendingQuestion")).isFalse();
                    assertThat(app.send(session, "你好", null).path("text").asString()).isEqualTo("你好！");
                    JsonNode next = app.question(session, app.send(session, "再问我一次", null));
                    JsonNode old = JSON.readTree(Files.readString(browserCache));
                    assertThat(next.path("toolCallId")).isEqualTo(old.path("toolCallId"));
                    assertThat(next.path("interruptionId")).isNotEqualTo(old.path("interruptionId"));
                    app.reject(session, "迟到的回答", old);
                    assertThat(app.respond(session, "本周", next).path("text").asString()).isEqualTo("收到");
                }
                default -> throw new IllegalArgumentException(args[0]);
            }
        }
    }

    private static final class RunningApp implements AutoCloseable {
        final List<Prompt> prompts = new CopyOnWriteArrayList<>();
        final ConfigurableApplicationContext context;
        final HttpClient browser = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
        final URI base;
        JsonNode csrf;

        RunningApp(DriverManagerDataSource db, boolean register) throws Exception {
            this(db, register, prompt -> Flux.just(new ChatResponse(List.of(new Generation(script(prompt))))));
        }

        RunningApp(DriverManagerDataSource db, boolean register, Function<Prompt, Flux<ChatResponse>> responses) throws Exception {
            ChatModel model = mock(ChatModel.class);
            doAnswer(invocation -> {
                Prompt prompt = invocation.getArgument(0);
                prompts.add(prompt);
                return responses.apply(prompt);
            }).when(model).stream(any(Prompt.class));
            context = new SpringApplicationBuilder(RuntimeImplApplication.class)
                    .initializers(ctx -> ctx.getBeanFactory().registerSingleton("chatTestModel", model))
                    .run("--server.port=0", "--spring.config.import=", "--app.chat.summary.provider=",
                            "--app.chat.providers.openrouter.api-key=", "--app.chat.providers.openrouter.model=",
                            "--spring.datasource.url=" + db.getUrl(), "--spring.datasource.username=" + db.getUsername(),
                            "--spring.datasource.password=" + db.getPassword(),
                            "--spring.flyway.placeholders.bootstrapAdminPasswordHash=" + PostgresTestDatabase.TEST_HASH);
            assertThat(context.getBeansOfType(ChatWorkflow.class)).isEmpty();
            base = URI.create("http://127.0.0.1:" + context.getEnvironment().getRequiredProperty("local.server.port"));
            csrf = get("/api/auth/csrf");
            if (register) assertThat(post("/api/auth/register","application/json",
                    "{\"username\":\"analyst\",\"password\":\"analysis-password\"}").statusCode()).isEqualTo(201);
            HttpResponse<String> login = post("/api/auth/login", "application/x-www-form-urlencoded", "username=analyst&password=analysis-password");
            assertThat(login.statusCode()).isEqualTo(200);
            csrf = get("/api/auth/csrf");
        }

        JsonNode respond(String session, String answer, JsonNode question) throws Exception {
            int before = prompts.size();
            JsonNode completed = send(session, answer, question);
            List<Message> messages = prompts.get(before).getInstructions();
            ToolResponseMessage receipt = (ToolResponseMessage) messages.get(messages.size() - 1);
            assertThat(receipt.getResponses()).singleElement().satisfies(r -> {
                assertThat(r.id()).isEqualTo(CALL);
                assertThat(r.name()).isEqualTo(ASK);
                assertThat(r.responseData()).isEqualTo(answer);
            });
            AssistantMessage batch = (AssistantMessage) messages.get(messages.size() - 2);
            assertThat(batch.getToolCalls()).singleElement().satisfies(call -> {
                assertThat(call.id()).isEqualTo(CALL);
                assertThat(JSON.readTree(call.arguments()).path("question")).isEqualTo(question.path("question"));
            });
            assertThat(messages.stream().filter(ToolResponseMessage.class::isInstance)
                    .map(ToolResponseMessage.class::cast).flatMap(message -> message.getResponses().stream())
                    .filter(r -> r.id().equals(CALL) && r.responseData().equals(answer))).hasSize(1);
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

        JsonNode history(String session) throws Exception { return get("/api/conversations/" + session); }
        JsonNode get(String path) throws Exception {
            HttpResponse<String> response = browser.send(HttpRequest.newBuilder(base.resolve(path)).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).withFailMessage(response.body()).isEqualTo(200);
            return JSON.readTree(response.body());
        }
        HttpResponse<String> post(String path, String type, String body) throws Exception {
            return browser.send(postRequest(path, type, body), HttpResponse.BodyHandlers.ofString());
        }
        HttpRequest postRequest(String path, String type, String body) {
            return HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(20))
                    .header("Content-Type", type).header(csrf.path("headerName").asString(), csrf.path("token").asString())
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        }
        HttpResponse<String> chat(String session, String answer, JsonNode question) throws Exception {
            Map<String, Object> body = new LinkedHashMap<String,Object>();
            body.put("sessionId", session);
            body.put("message", answer);
            if (question != null) body.put("feedback", Map.of("interruptionId", question.path("interruptionId").asString(),
                    "toolCallId", question.path("toolCallId").asString()));
            return post("/api/chat/stream", "application/json", JSON.writeValueAsString(body));
        }
        JsonNode send(String session, String answer, JsonNode question) throws Exception {
            HttpResponse<String> response = chat(session, answer, question);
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
        assertThat(tools(prompt)).contains(ASK).doesNotContain("start_workflow");
        Message last = prompt.getInstructions().get(prompt.getInstructions().size() - 1);
        if (last instanceof ToolResponseMessage) return new AssistantMessage("收到");
        if ("你好".equals(last.getText())) return new AssistantMessage("你好！");
        return AssistantMessage.builder().toolCalls(List.of(new AssistantMessage.ToolCall(CALL, "function", ASK,
                "{\"question\":\"是否确认？\"}"))).build();
    }
}
