package com.datagent.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.datagent.api.ChatStream;
import com.datagent.api.ChatStream.Frame;
import com.datagent.memory.MemoryRequestAssembly;
import com.datagent.model.ResponsesModelConfiguration;
import com.datagent.persistence.SessionMessage;
import com.datagent.persistence.SessionStore;
import com.datagent.session.PostgresTest;
import com.datagent.tool.execution.ToolExecution;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
class ResponsesRunIntegrationTest extends PostgresTest {
    private static final JsonMapper JSON = new JsonMapper();
    private static final String DONE = "data: [DONE]\n\n";
    private static final String QUESTION = "现在几点？";
    @Autowired SessionStore sessions;
    @Autowired ToolExecution tools;
    @Autowired AgentDefinition agent;
    @Autowired ConversationContextService contexts;
    @Autowired MemoryRequestAssembly memories;
    @Autowired SessionGraph graph;
    @Autowired JdbcTemplate jdbc;
    @Value("${agent.context.answer-tokens}") int answerTokens;
    private final List<Frame> frames = new ArrayList<>();

    @ParameterizedTest
    @CsvSource({"in_progress,{}", "incomplete,{}", "completed,[]", "completed,''"})
    void rejectsWholeBatchWhenSecondCallIsIncomplete(String status, String arguments) throws Exception {
        var valid = call("first", "a", "completed", "{}");
        var invalid = call("second", "b", status, arguments);
        rejected(terminal("completed", Map.of("output", List.of(valid, invalid))), 1, "调用");
    }

    @Test void rejectsRepeatedCallIdAcrossInterleavedArgumentStreams() throws Exception {
        var first = call("fc_first", "duplicate", "completed", "{}");
        var second = call("fc_second", "duplicate", "completed", "{}");
        String stream = event("response.created", Map.of("response", Map.of("id", "resp_test", "model", "test-model",
                        "created_at", 1, "status", "in_progress", "output", List.of())))
                + event("response.output_item.added", Map.of("output_index", 0,
                        "item", call("fc_first", "duplicate", "in_progress", "")))
                + event("response.output_item.added", Map.of("output_index", 1,
                        "item", call("fc_second", "duplicate", "in_progress", "")))
                + event("response.function_call_arguments.delta", Map.of("output_index", 1, "item_id", "fc_second", "delta", "{}"))
                + event("response.function_call_arguments.delta", Map.of("output_index", 0, "item_id", "fc_first", "delta", "{}"))
                + event("response.output_item.done", Map.of("output_index", 0, "item", first))
                + event("response.output_item.done", Map.of("output_index", 1, "item", second))
                + terminal("completed", Map.of("output", List.of(first, second)));
        rejected(stream, 1, "重复");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", DONE})
    void retriesEmptyTransportWithoutATerminalSnapshot(String body) throws Exception {
        rejected(body, 3, "终止");
    }

    @Test void doneMarkerAfterAnItemCannotAuthorizeItsExecution() throws Exception {
        String body = event("response.output_item.done", Map.of("output_index", 0,
                "item", call("fc_first", "a", "completed", "{}"))) + DONE + "data: {\"type\":\"response.completed\"";
        rejected(body, 3, "终止");
    }

    @ParameterizedTest
    @ValueSource(strings = {"incomplete", "completed"})
    void countsRealUsageOnceEvenWhenOutputIsTruncated(String status) throws Exception {
        int output = status.equals("completed") ? answerTokens : 0;
        var fields = new LinkedHashMap<String, Object>();
        fields.put("usage", usage(37, output));
        fields.put("output", List.of(call("fc_first", "a", "completed", "{}")));
        if (status.equals("incomplete")) fields.put("incomplete_details", Map.of("reason", "max_output_tokens"));
        var run = rejected(terminal(status, fields), 1, "截断");
        assertUsage(run, 37, output);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rejectsEventsAfterTerminalBeforeDispatchingTools(boolean anotherTerminal) throws Exception {
        var tool = call("fc_first", "a", "completed", "{}");
        var body = terminal("completed", Map.of("output", List.of(tool), "usage", usage(7, 3)));
        String tail = anotherTerminal ? terminal("completed", Map.of("usage", usage(99, 11)))
                : event("response.output_item.done", Map.of("output_index", 1,
                        "item", call("fc_second", "b", "completed", "{}")));
        var run = rejected(body + tail, 1, "终止");
        assertUsage(run, 7, 3);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void refusalTextIsDeliveredAndSavedOnceEvenIfTheConnectionEnds(boolean completed) throws Exception {
        String body = event("response.refusal.delta", Map.of("delta", "暂时"))
                + event("response.refusal.delta", Map.of("delta", "无法回答"));
        if (completed) body += terminal("completed", Map.of()) + DONE;
        var run = run(body, 1);
        assertThat(run.status()).isEqualTo(completed ? SessionStore.SUCCEEDED : SessionStore.FAILED);
        assertThat(frames).filteredOn(f -> Frame.DELTA.equals(f.type())).extracting(Frame::text)
                .containsExactly("暂时", "无法回答");
        assertThat(run.messages()).extracting(SessionMessage::content).containsExactly(QUESTION, "暂时无法回答");
    }

    @Test void providerErrorIsRecordedWithoutRetry() throws Exception {
        rejected(terminal("failed", Map.of("error", Map.of("code", "server_error", "message", "fixture failure"))),
                1, "server_error");
    }

    private SessionStore.RunView rejected(String body, int requests, String reason) throws Exception {
        var run = run(body, requests);
        assertThat(run.status()).isEqualTo(SessionStore.FAILED);
        assertThat(run.failure()).contains(reason);
        assertThat(frames.getLast().type()).isEqualTo(Frame.FAILED);
        assertThat(frames.getLast().text()).isEqualTo(run.failure());
        assertThat(run.messages()).extracting(SessionMessage::role).containsExactly(SessionMessage.USER);
        return run;
    }

    private SessionStore.RunView run(String body, int expectedRequests) throws Exception {
        var calls = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/responses", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                int attempt = calls.incrementAndGet();
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(attempt <= expectedRequests ? 200 : 400, 0);
                if (attempt <= expectedRequests) exchange.getResponseBody().write(body.getBytes(StandardCharsets.UTF_8));
            }
        });
        server.start();
        var configuration = new ResponsesModelConfiguration();
        var address = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/responses");
        var sdk = configuration.openAiClient(address, "", Duration.ofSeconds(5));
        try {
            var runner = new AgentRunner(sessions, tools, agent, configuration.responsesChatModel(sdk), contexts, memories, graph);
            String session = sessions.createSession(agent.key(), ENVIRONMENT_ID);
            var turn = sessions.openTurn(session, SessionMessage.user(QUESTION));
            ChatStream.write(runner, turn, frames::add);
            var snapshot = sessions.snapshot(session);
            assertThat(snapshot.activeRunId()).isNull();
            assertThat(calls.get()).isEqualTo(expectedRequests);
            assertThat(frames).extracting(Frame::type).doesNotContain(Frame.TOOL_STARTED, Frame.TOOL_FINISHED);
            assertThat(jdbc.queryForObject("SELECT business_calls FROM agent_run_usage WHERE run_id=?", Long.class, turn.runId()))
                    .isEqualTo((long) expectedRequests);
            return snapshot.runs().getFirst();
        } finally {
            sdk.close();
            server.stop(0);
        }
    }

    private void assertUsage(SessionStore.RunView run, long input, long output) {
        assertThat(jdbc.queryForMap("SELECT * FROM agent_run_usage WHERE run_id=?", run.id()))
                .containsEntry("input_tokens", input).containsEntry("output_tokens", output)
                .containsEntry("input_reported_calls", 1L).containsEntry("output_reported_calls", 1L);
    }

    private static Map<String, Object> call(String itemId, String callId, String status, String arguments) {
        return Map.of("type", "function_call", "id", itemId, "call_id", callId, "name", "current_time",
                "status", status, "arguments", arguments);
    }

    private static Map<String, Integer> usage(int input, int output) {
        return Map.of("input_tokens", input, "output_tokens", output, "total_tokens", input + output);
    }

    private static String terminal(String status, Map<String, Object> fields) {
        var response = new LinkedHashMap<>(fields);
        response.put("status", status);
        response.put("id", "resp_test");
        response.put("created_at", 1);
        response.put("model", "test-model");
        response.putIfAbsent("output", List.of());
        return event("response." + status, Map.of("response", response));
    }

    private static String event(String type, Map<String, Object> fields) {
        var data = new LinkedHashMap<>(fields);
        data.put("type", type);
        return "data: " + JSON.writeValueAsString(data) + "\n\n";
    }
}
