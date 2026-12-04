package com.metricplatform.runtimeimpl.api;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import com.metricplatform.runtimeimpl.RuntimeImplApplication;
import com.metricplatform.runtimeimpl.persistence.PostgresSaver;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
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
import org.springframework.ai.session.SessionService;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import reactor.core.publisher.Flux;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

/** 使用同一 PostgreSQL 实例启动两次应用，验证迁移、恢复和工具回执回放。 */
class ConversationRestartTest {
    /** 跨应用重启继续提问的会话 ID。 */
    private static final String SESSION_ID = "restart-fixture";
    /** 模拟退出时仍缺少工具回执的会话 ID。 */
    private static final String ABANDONED = "abandoned-fixture";
    /** 提交提问并读取 SSE 的入口。 */
    private static final String STREAM = "/api/chat/stream";
    /** 获取、查看和删除已保存会话的入口。 */
    private static final String HISTORY = "/api/conversations";
    /** 解析历史详情并编码测试请求。 */
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** 访问每次启动后分配的本地 HTTP 端口。 */
    private final HttpClient http = HttpClient.newHttpClient();

    @Test
    void migratesLegacyMessagesAndContinuesWithTheirToolResults() throws Exception {
        try (var db = EmbeddedPostgres.builder().setServerConfig("unix_socket_directories", "").start()) {
            var dataSource = db.getPostgresDatabase();
            Flyway.configure().dataSource(dataSource).target("1").load().migrate();
            var jdbc = new JdbcTemplate(dataSource);
            jdbc.update("INSERT INTO chat_session (thread_id, title) VALUES (?, ?)", SESSION_ID, "旧提问");
            jdbc.update("INSERT INTO chat_run (run_id, thread_id, status) VALUES ('run-1', ?, 'COMPLETED')", SESSION_ID);
            jdbc.update("""
                    INSERT INTO chat_message (id, run_id, message_seq, role, content, iteration) VALUES
                    ('m1', 'run-1', 0, 'user', '旧提问', 0), ('m4', 'run-1', 4, 'assistant', '旧答复', 2)
                    """);

            jdbc.update("""
                    INSERT INTO chat_message (id, run_id, message_seq, role, content, iteration, calls_json)
                    VALUES ('m2', 'run-1', 1, 'assistant', '查两项', 1,
                        '[{"id":"b","name":"calculate","arguments":"{}"},{"id":"a","name":"calculate","arguments":"{}"}]')
                    """);
            jdbc.update("""
                    INSERT INTO chat_message (id, run_id, message_seq, role, content, iteration,
                        assistant_seq, call_id, tool_name, success, duration_ms) VALUES
                        ('m3a', 'run-1', 2, 'tool', '失败原因', 1, 1, 'b', 'calculate', false, 3000000000),
                        ('m3b', 'run-1', 3, 'tool', '42', 1, 1, 'a', 'calculate', true, 12)
                    """);

            jdbc.update("INSERT INTO chat_run (run_id, thread_id, status) VALUES ('run-2', ?, 'CANCELLED')", SESSION_ID);
            jdbc.update("""
                    INSERT INTO chat_message (id, run_id, message_seq, role, content, iteration, partial) VALUES
                        ('m5', 'run-2', 0, 'user', '后来取消的提问', 0, false),
                        ('m6', 'run-2', 1, 'assistant', '取消前的片段', 1, true)
                    """);

            try (var app = boot(db, prompt -> {
                assertThat(prompt.getInstructions()).extracting(Message::getText)
                        .containsSubsequence("旧提问", "旧答复", "继续")
                        .doesNotContain("后来取消的提问", "取消前的片段");
                var assistant = (AssistantMessage) prompt.getInstructions().stream()
                        .filter(AssistantMessage.class::isInstance).findFirst().orElseThrow();
                assertThat(assistant.getToolCalls()).containsExactly(
                        new AssistantMessage.ToolCall("b", "function", "calculate", "{}"),
                        new AssistantMessage.ToolCall("a", "function", "calculate", "{}"));
                var results = prompt.getInstructions().stream().filter(ToolResponseMessage.class::isInstance)
                        .map(ToolResponseMessage.class::cast).findFirst().orElseThrow().getResults();
                assertThat(results).extracting(ToolResultPart::id).containsExactly("b", "a");
                assertThat(results).extracting(ToolResultPart::isError).containsExactly(true, false);
                return new AssistantMessage("新答复");
            })) {
                var sessions = app.getBean(SessionService.class);
                assertThat(sessions.getEventVersion(SESSION_ID)).isEqualTo(7);
                var history = call(app, "GET", HISTORY + "/" + SESSION_ID, null);
                assertThat(history.body()).contains("旧答复", "失败原因", "取消前的片段", "\"result\":\"42\"",
                        "\"durationMs\":3000000000", "\"durationMs\":12");
                var recent = JSON.readTree(call(app, "GET", HISTORY, null).body());
                assertThat(recent.get(0).path("sessionId").asString()).isEqualTo(SESSION_ID);
                var answer = call(app, "POST", STREAM, Map.of("sessionId", SESSION_ID, "message", "继续"));
                assertThat(answer.body()).contains("event:COMPLETED", "\"sessionId\":\"" + SESSION_ID + "\"", "新答复")
                        .doesNotContain("event:TOOL_STARTED");
                assertThat(sessions.getEventVersion(SESSION_ID)).isEqualTo(9);
            }
        }
    }

    @Test
    void restoresOriginalSessionAcrossApplicationRestartWithoutReplayingTools() throws Exception {
        try (var db = EmbeddedPostgres.builder().setServerConfig("unix_socket_directories", "").start()) {
            AtomicInteger calls = new AtomicInteger();
            try (var first = boot(db, prompt -> {
                if (calls.getAndIncrement() == 0) {
                    return AssistantMessage.builder().content("先计算两次").toolCalls(List.of(
                            new AssistantMessage.ToolCall("add-one", "function", "calculate", "{\"operation\":\"ADD\",\"left\":5,\"right\":7}"),
                            new AssistantMessage.ToolCall("add-two", "function", "calculate", "{\"operation\":\"ADD\",\"left\":6,\"right\":9}"))).build();
                }
                ToolResponseMessage observation = prompt.getInstructions().stream()
                        .filter(ToolResponseMessage.class::isInstance).map(ToolResponseMessage.class::cast)
                        .findFirst().orElseThrow();
                assertThat(observation.getResponses()).extracting(ToolResponseMessage.ToolResponse::responseData)
                        .containsExactly("12", "15");
                return new AssistantMessage("两项结果为 12 和 15");
            })) {
                var result = call(first, "POST", STREAM, Map.of("sessionId", SESSION_ID, "message", "请算两组"));
                assertThat(result.statusCode()).isEqualTo(200);
                assertThat(result.body()).contains("event:COMPLETED", "两项结果为 12 和 15");
                assertThat(calls).hasValue(2);

                // 两个调用中仅第一个回执已提交，模拟第二个回执落库前进程退出。
                PostgresSaver store = first.getBean(PostgresSaver.class);
                var incomplete = store.begin(ABANDONED, new UserMessage("未完成的订单"));
                store.appendAssistant(incomplete.getRunId(), 1, 1, AssistantMessage.builder().content("准备调用")
                        .toolCalls(List.of(new AssistantMessage.ToolCall("confirmed", "function", "calculate", "{}"),
                                new AssistantMessage.ToolCall("uncertain", "function", "calculate", "{}"))).build());
                store.appendToolResult(incomplete.getRunId(), 2, 1, 1, new ToolResultPart("confirmed", "calculate",
                        List.of(TextPart.of("已确认的结果")), false, null, Map.of()), 7);
                var duplicateQuestion = call(first, "POST", STREAM, Map.of("sessionId", ABANDONED, "message", "重复提交"));
                var deleteActiveSession = call(first, "DELETE", HISTORY + "/" + ABANDONED, null);
                for (var conflict : List.of(duplicateQuestion, deleteActiveSession)) {
                    assertThat(conflict.statusCode()).isEqualTo(409);
                    assertThat(JSON.readTree(conflict.body()).path("code").asString()).isEqualTo("ACTIVE_RUN");
                }
                assertThat(call(first, "GET", HISTORY + "/" + ABANDONED, null).body())
                        .contains("已确认的结果", "\"state\":\"success\"", "\"state\":\"pending\"", "\"state\":\"streaming\"");
            }
            try (var restarted = boot(db, prompt -> {
                String question = prompt.getUserMessage().getText();
                if (question.equals("刚才的两个数？")) {
                    assertThat(prompt.getInstructions()).extracting(Message::getText)
                            .contains("请算两组", "两项结果为 12 和 15");
                    assertThat(prompt.getInstructions().stream().filter(ToolResponseMessage.class::isInstance)
                            .map(ToolResponseMessage.class::cast).findFirst().orElseThrow().getResponses())
                            .extracting(ToolResponseMessage.ToolResponse::id).containsExactly("add-one", "add-two");
                } else {
                    assertThat(prompt.getInstructions()).extracting(Message::getText)
                            .doesNotContain("未完成的订单", "准备调用", "请算两组");
                }
                return new AssistantMessage("恢复后的回答");
            })) {
                assertThat(call(restarted, "GET", HISTORY, null).body()).contains(SESSION_ID, ABANDONED);
                var history = call(restarted, "GET", HISTORY + "/" + SESSION_ID, null);
                assertThat(history.statusCode()).isEqualTo(200);
                assertThat(history.body()).contains("先计算两次", "两项结果为 12 和 15",
                        "\"result\":\"12\"", "\"result\":\"15\"");
                assertThat(call(restarted, "GET", HISTORY + "/" + ABANDONED, null).body())
                        .contains("已确认的结果", "\"state\":\"success\"", "服务重启，本轮已中断", "\"state\":\"unknown\"");

                for (var request : List.of(Map.of("sessionId", SESSION_ID, "message", "刚才的两个数？"),
                        Map.of("sessionId", ABANDONED, "message", "重新问"))) {
                    var answer = call(restarted, "POST", STREAM, request);
                    assertThat(answer.body()).contains("恢复后的回答", "event:COMPLETED").doesNotContain("event:TOOL_STARTED");
                }
                assertThat(call(restarted, "DELETE", HISTORY + "/" + SESSION_ID, null).statusCode()).isEqualTo(204);
                assertThat(call(restarted, "GET", HISTORY + "/" + SESSION_ID, null).statusCode()).isEqualTo(404);
                assertThat(restarted.getBean(SessionService.class).findById(SESSION_ID)).isNull();
                assertThat(call(restarted, "POST", STREAM, Map.of("sessionId", SESSION_ID, "message", "清空后再问")).body())
                        .contains("恢复后的回答", "event:COMPLETED");
            }
        }
    }

    private static ServletWebServerApplicationContext boot(EmbeddedPostgres db, Function<Prompt, AssistantMessage> respond) {
        return (ServletWebServerApplicationContext) application(respond)
                .run("--server.port=0", "--spring.datasource.url=" + db.getJdbcUrl("postgres", "postgres"),
                        "--spring.datasource.username=postgres", "--spring.datasource.password=");
    }

    private static SpringApplicationBuilder application(Function<Prompt, AssistantMessage> respond) {
        return new SpringApplicationBuilder(RuntimeImplApplication.class)
                .initializers(context -> ((GenericApplicationContext) context).registerBean("testModel", ChatModel.class,
                        () -> new ChatModel() {
                            @Override public ChatResponse call(Prompt prompt) {
                                throw new AssertionError("不应调用同步模型");
                            }

                            @Override public Flux<ChatResponse> stream(Prompt prompt) {
                                return Flux.defer(() -> Flux.just(new ChatResponse(List.of(new Generation(respond.apply(prompt))))));
                            }
                        }));
    }

    private HttpResponse<String> call(ServletWebServerApplicationContext app, String method, String path,
            Map<String, String> payload) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.getWebServer().getPort() + path));
        if (payload != null) request.header("Content-Type", "application/json");
        return this.http.send(request.method(method, payload == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(payload))).build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
