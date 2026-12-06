package com.metricplatform.runtimeimpl.config;

import com.metricplatform.runtimeimpl.RuntimeImplApplication;
import com.metricplatform.runtimeimpl.workflow.ChatWorkflow;
import org.springframework.ai.chat.messages.Message;
import com.metricplatform.runtimeimpl.persistence.H2TestDatabase;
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

class ChatInterruptionIT {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String ASK = "ask_user";
    private static final String CALL = "K7";
    /** 用独立 JVM 排除进程内单例或缓存替数据库保住等待点的可能。 */
    @ParameterizedTest
    @ValueSource(strings = {"h2", "postgres"})
    void ordinaryChatCanAskAndResumeAcrossProcessRestartsWithoutAWorkflow(String engine, @TempDir Path directory) throws Exception {
        if (engine.equals("h2")) {
            runProcesses(H2TestDatabase.dataSource(directory), "db/h2", directory);
        } else {
            try (PostgreSQLContainer pg = new PostgreSQLContainer("postgres:16-alpine")) {
                pg.start();
                runProcesses(new DriverManagerDataSource(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword()),
                        "db/migration", directory);
            }
        }
    }

    private void runProcesses(DriverManagerDataSource db, String migrations, Path directory) throws Exception {
        for (String phase : List.of("wait", "respond", "replay")) {
            Path log = directory.resolve(phase + ".log");
            ProcessBuilder command = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", System.getProperty("java.class.path"), getClass().getName(), phase,
                    directory.resolve("old-browser-question.json").toString(), migrations);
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

    public static void main(String[] args) throws Exception {
        DriverManagerDataSource db = new DriverManagerDataSource(System.getenv("TEST_DB_URL"), System.getenv("TEST_DB_USER"),
                System.getenv("TEST_DB_PASS"));
        Path browserCache = Path.of(args[1]);
        try (RunningApp app = new RunningApp(db, args[2], args[0].equals("wait"))) {
            String session = "chat";
            switch (args[0]) {
                case "wait" -> {
                    JsonNode pending = app.question(session, app.send(session, "请问我一个问题", null));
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

        RunningApp(DriverManagerDataSource db, String migrations, boolean register) throws Exception {
            ChatModel model = mock(ChatModel.class);
            doAnswer(invocation -> {
                Prompt prompt = invocation.getArgument(0);
                prompts.add(prompt);
                return Flux.just(new ChatResponse(List.of(new Generation(script(prompt)))));
            }).when(model).stream(any(Prompt.class));
            context = new SpringApplicationBuilder(RuntimeImplApplication.class)
                    .initializers(ctx -> ctx.getBeanFactory().registerSingleton("chatTestModel", model))
                    .run("--server.port=0", "--spring.config.import=", "--app.chat.summary.provider=",
                            "--app.chat.providers.openrouter.api-key=", "--app.chat.providers.openrouter.model=",
                            "--spring.datasource.url=" + db.getUrl(), "--spring.datasource.username=" + db.getUsername(),
                            "--spring.datasource.password=" + db.getPassword(), "--spring.flyway.locations=classpath:" + migrations,
                            "--spring.flyway.placeholders.bootstrapAdminPasswordHash=" + H2TestDatabase.TEST_HASH);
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
            return browser.send(HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(20))
                    .header("Content-Type", type).header(csrf.path("headerName").asString(), csrf.path("token").asString())
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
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
