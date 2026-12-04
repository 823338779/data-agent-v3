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
import com.metricplatform.runtimeimpl.persistence.ConversationStore;
import com.metricplatform.runtimeimpl.persistence.ConversationStore.Entry;
import com.metricplatform.runtimeimpl.persistence.ConversationStore.Status;
import com.metricplatform.runtimeimpl.persistence.MemorySaver;
import com.metricplatform.runtimeimpl.persistence.Saver;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import reactor.core.publisher.Flux;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

class ConversationRestartTest {
    private static final String THREAD = "restart-fixture";
    private static final String ABANDONED = "abandoned-fixture";
    private static final String STREAM = "/api/chat/stream";
    private static final String HISTORY = "/api/conversations";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final HttpClient http = HttpClient.newHttpClient();

    @Test
    void servesMemoryConversationsWithoutADatabase() throws Exception {
        try (var app = application(prompt -> new AssistantMessage("内存答复")).profiles("memory")
                .run("--server.port=0", "--spring.datasource.url=jdbc:postgresql://127.0.0.1:1/unused")) {
            var server = (ServletWebServerApplicationContext) app;
            assertThat(app.getBeansOfType(javax.sql.DataSource.class)).isEmpty();
            assertThat(call(server, "POST", STREAM, Map.of("threadId", THREAD, "message", "内存提问")).body())
                    .contains("event:COMPLETED");
            assertThat(call(server, "GET", HISTORY, null).body()).contains(THREAD);
            assertThat(call(server, "GET", HISTORY + "/" + THREAD, null).body()).contains("内存提问", "内存答复");
            assertThat(call(server, "DELETE", HISTORY + "/" + THREAD, null).statusCode()).isEqualTo(204);
            assertThat(call(server, "GET", HISTORY + "/" + THREAD, null).statusCode()).isEqualTo(404);
        }
    }

    @Test
    void usesTheProvidedSaverForStartupStreamingAndHistory() throws Exception {
        Saver provided = new MemorySaver();
        provided.begin(ABANDONED, "遗留提问");
        try (var app = (ServletWebServerApplicationContext) application(prompt -> new AssistantMessage("已接入"))
                .profiles("memory")
                .initializers(context -> ((GenericApplicationContext) context)
                        .registerBean("providedSaver", Saver.class, () -> provided))
                .run("--server.port=0")) {
            assertThat(provided.snapshot(ABANDONED).orElseThrow().runs().get(0).status()).isEqualTo(Status.INTERRUPTED);
            assertThat(call(app, "GET", HISTORY, null).body()).contains(ABANDONED);
            assertThat(call(app, "POST", STREAM, Map.of("threadId", THREAD, "message", "新提问")).body())
                    .contains("event:COMPLETED");
            assertThat(provided.snapshot(THREAD).orElseThrow().runs().get(0).entries()).extracting(Entry::text)
                    .containsExactly("新提问", "已接入");
            assertThat(call(app, "GET", HISTORY + "/" + THREAD, null).body()).contains("已接入");
            assertThat(call(app, "DELETE", HISTORY + "/" + THREAD, null).statusCode()).isEqualTo(204);
            assertThat(provided.snapshot(THREAD)).isEmpty();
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
                var result = call(first, "POST", STREAM, Map.of("threadId", THREAD, "message", "请算两组"));
                assertThat(result.statusCode()).isEqualTo(200);
                assertThat(result.body()).contains("event:COMPLETED", "两项结果为 12 和 15");
                assertThat(calls).hasValue(2);

                // 模拟进程退出时已保存助手调用，但工具结果尚未写入。
                ConversationStore store = first.getBean(ConversationStore.class);
                var incomplete = store.begin(ABANDONED, "未完成的订单");
                store.append(incomplete.id(), Entry.assistant(1, 1, "准备调用",
                        "[{\"id\":\"uncertain\",\"name\":\"calculate\",\"arguments\":\"{}\"}]", false));
                assertThat(call(first, "POST", STREAM, Map.of("threadId", ABANDONED, "message", "重复提交")).statusCode())
                        .isEqualTo(409);
                assertThat(call(first, "DELETE", HISTORY + "/" + ABANDONED, null).statusCode()).isEqualTo(409);
                assertThat(call(first, "GET", HISTORY + "/" + ABANDONED, null).body())
                        .contains("\"state\":\"pending\"", "\"state\":\"streaming\"");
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
                assertThat(call(restarted, "GET", HISTORY, null).body()).contains(THREAD, ABANDONED);
                var history = call(restarted, "GET", HISTORY + "/" + THREAD, null);
                assertThat(history.statusCode()).isEqualTo(200);
                assertThat(history.body()).contains("先计算两次", "两项结果为 12 和 15",
                        "\"result\":\"12\"", "\"result\":\"15\"");
                assertThat(call(restarted, "GET", HISTORY + "/" + ABANDONED, null).body())
                        .contains("服务重启，本轮已中断", "\"state\":\"unknown\"");

                for (var request : List.of(Map.of("threadId", THREAD, "message", "刚才的两个数？"),
                        Map.of("threadId", ABANDONED, "message", "重新问"))) {
                    var answer = call(restarted, "POST", STREAM, request);
                    assertThat(answer.body()).contains("恢复后的回答", "event:COMPLETED").doesNotContain("event:TOOL_STARTED");
                }
                assertThat(call(restarted, "DELETE", HISTORY + "/" + THREAD, null).statusCode()).isEqualTo(204);
                assertThat(call(restarted, "GET", HISTORY + "/" + THREAD, null).statusCode()).isEqualTo(404);
                assertThat(call(restarted, "POST", STREAM, Map.of("threadId", THREAD, "message", "清空后再问")).body())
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
