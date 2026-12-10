package com.dataagent.app.persistence;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicInteger;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.dataagent.app.RuntimeImplApplication;
import com.dataagent.app.account.AccountPrincipal;
import com.dataagent.app.account.AccountService;
import com.dataagent.persistence.entity.ChatRunEntity;
import com.dataagent.persistence.service.ChatRunService;
import com.dataagent.persistence.service.GitChangeSetService;
import com.dataagent.persistence.service.HistoryMessageService;
import com.dataagent.persistence.service.WorkflowStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.context.WebApplicationContext;
import reactor.core.publisher.Flux;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.webAppContextSetup;

/** 真实 HTTP 控制器、ReAct、工具和 PostgreSQL；仅替换模型响应和远端 Gitea。 */
class DbtWorkflowIT {
    private static final String BASE = "a".repeat(40), SHA = "b".repeat(40), BLOB = "c".repeat(40);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final AccountPrincipal USER = new AccountPrincipal(PostgresTestDatabase.ADMIN, "admin", "test");
    private static final String SESSION = "daily-refunds";
    private static final String SQL = "select store_id, cast(refunded_at as date) as day, sum(amount) as refunds "
            + "from {{ ref('refunds') }} group by 1, 2";
    @RegisterExtension final PostgresTestDatabase database = new PostgresTestDatabase();
    private final Queue<AssistantMessage> script = new ArrayDeque<>();
    private final List<Prompt> prompts = new ArrayList<>();
    private final AtomicInteger writes = new AtomicInteger();
    private final AtomicInteger sourceReads = new AtomicInteger();
    private final Map<String, String> savedFiles = new LinkedHashMap<>();
    private int callSequence;
    private String commitMessage;
    private boolean loseReceipt;
    private HttpServer server;
    private ConfigurableApplicationContext app;
    private MockMvc http;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/repos/team/dbt/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                String query = exchange.getRequestURI().getRawQuery();
                Object body;
                int status = 200;
                if ("POST".equals(exchange.getRequestMethod())) {
                    writes.incrementAndGet();
                    JsonNode commit = JSON.readTree(exchange.getRequestBody());
                    commitMessage = commit.path("message").asText();
                    for (JsonNode file : commit.path("files")) {
                        savedFiles.put(file.path("path").asText(), new String(Base64.getDecoder()
                                .decode(file.path("content").asText()), StandardCharsets.UTF_8));
                    }
                    status = loseReceipt ? 500 : 201;
                    body = Map.of("commit", Map.of("sha", SHA, "html_url", "https://git.example/commit/" + SHA));
                } else if (path.endsWith("/branches/main")) {
                    body = Map.of("commit", Map.of("id", writes.get() == 0 ? BASE : SHA));
                } else if (path.contains("/git/trees/")) {
                    List<Map<String, String>> tree = new ArrayList<>();
                    tree.add(Map.of("path", "upstream.sql", "mode", "100644", "sha", BLOB));
                    if (path.endsWith(SHA)) savedFiles.keySet().forEach(file ->
                            tree.add(Map.of("path", file, "mode", "100644", "sha", BLOB)));
                    body = Map.of("tree", tree);
                } else if (path.contains("/raw/")) {
                    String file = path.substring(path.indexOf("/raw/") + 5);
                    if (file.equals("upstream.sql")) sourceReads.incrementAndGet();
                    body = file.equals("upstream.sql") ? "select refunded_at, order_date, store_id, amount from refunds"
                            : query.contains(SHA) ? savedFiles.get(file) : null;
                    if (body == null) { status = 404; body = ""; }
                } else if (path.endsWith("/commits")) {
                    body = List.of(Map.of("sha", SHA, "html_url", "https://git.example/commit/" + SHA,
                            "commit", Map.of("message", commitMessage), "parents", List.of(Map.of("sha", BASE))));
                } else {
                    status = 404;
                    body = "";
                }
                byte[] bytes = body instanceof String s ? s.getBytes(StandardCharsets.UTF_8) : JSON.writeValueAsBytes(body);
                exchange.sendResponseHeaders(status, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        startApp();
        app.getBean(AccountService.class).saveConfiguration(USER.userId(), "team/dbt", "test-token", 0);
    }

    private void startApp() {
        ChatModel model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenAnswer(inv -> {
            prompts.add(inv.getArgument(0));
            return Flux.just(new ChatResponse(List.of(new Generation(script.remove()))));
        });
        DriverManagerDataSource db = database.dataSource();
        app = new SpringApplicationBuilder(RuntimeImplApplication.class, PostgresTestDatabase.TestMappers.class)
                .profiles("workflow-discovery-test").web(WebApplicationType.SERVLET)
                .initializers(context -> context.getBeanFactory().registerSingleton("scriptedChatModel", model))
                .run("--server.port=0", "--spring.datasource.url=" + db.getUrl(),
                        "--app.chat.summary.provider=", "--app.chat.providers.openrouter.api-key=",
                        "--app.chat.max-tokens-before-summary=50000", "--app.chat.max-iterations=16",
                        "--spring.datasource.username=" + db.getUsername(), "--spring.datasource.password=" + db.getPassword(),
                        "--app.chat.gitea.api-url=http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1",
                        "--spring.config.import=", "--spring.flyway.placeholders.bootstrapAdminPasswordHash=" + PostgresTestDatabase.TEST_HASH);
        http = webAppContextSetup((WebApplicationContext) app).apply(springSecurity()).build();
    }

    @AfterEach
    void close() {
        if (app != null) app.close();
        if (server != null) server.stop(0);
    }

    private void answer(String text) { script.add(new AssistantMessage(text)); }

    @Test
    void discoversAnotherWorkflowComponentAndResumesItAfterRestart() throws Exception {
        ReportWorkflow report = app.getBean(ReportWorkflow.class);
        assertThat(report.builds).isEqualTo(1);
        tool("startWorkFlow", Map.of("workflow", "report", "request", "生成报表"));
        JsonNode question = send("生成报表", null, null).get("pendingQuestion");
        assertThat(question.get("question").asText()).isEqualTo("报表周期？");
        ToolCallingChatOptions options = (ToolCallingChatOptions) prompts.get(0).getOptions();
        assertThat(options.getToolCallbacks()).map(ToolCallback::getToolDefinition)
                .filteredOn(definition -> "startWorkFlow".equals(definition.name())).singleElement()
                .satisfies(definition -> assertThat(definition.description())
                        .contains("dbt-modeling", "report — 按用户选择的周期生成报表"));
        String other = "monthly-sales";
        tool("startWorkFlow", Map.of("workflow", "report", "request", "生成销售报表"));
        JsonNode otherQuestion = send(other, "生成销售报表", null, null).get("pendingQuestion");
        assertThat(send(other, "上月", otherQuestion, null).get("text").asText()).isEqualTo(other + " 的报表周期为上月");
        assertThat(report.builds).isEqualTo(1);

        app.close();
        startApp();
        ReportWorkflow restarted = app.getBean(ReportWorkflow.class);
        assertThat(restarted.builds).isEqualTo(1);
        assertThat(send("本月", question, null).get("text").asText()).isEqualTo(SESSION + " 的报表周期为本月");
        assertThat(restarted.builds).isEqualTo(1);
        assertThat(prompts).hasSize(2);
    }

    private void tool(String name, Map<String, ?> args) throws Exception {
        script.add(AssistantMessage.builder().toolCalls(List.of(new AssistantMessage.ToolCall(
                "call-" + ++callSequence, "function", name, JSON.writeValueAsString(args)))).build());
    }

    private JsonNode send(String text, JsonNode question, String action) throws Exception {
        return send(SESSION, text, question, action);
    }

    private JsonNode send(String session, String text, JsonNode question, String action) throws Exception {
        Map<String, Object> body = request(text, question, action);
        body.put("sessionId", session);
        MvcResult async = http.perform(post("/api/chat/stream").with(user(USER)).with(csrf())
                .contentType("application/json").content(JSON.writeValueAsBytes(body)))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.request().asyncStarted()).andReturn();
        async.getAsyncResult(30000);
        String sse = http.perform(asyncDispatch(async)).andExpect(status().isOk()).andReturn()
                .getResponse().getContentAsString(StandardCharsets.UTF_8);
        List<String> payloads = sse.lines().filter(line -> line.startsWith("data:")).toList();
        JsonNode terminal = JSON.readTree(payloads.get(payloads.size() - 1).substring(5));
        assertThat(terminal.path("type").asText()).as(sse).isEqualTo("COMPLETED");
        return terminal;
    }

    private Map<String, Object> request(String text, JsonNode question, String action) {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("sessionId", SESSION, "message", text));
        if (question != null) {
            Map<String, String> feedback = new LinkedHashMap<>();
            feedback.put("toolCallId", question.get("toolCallId").asText());
            if (action != null) feedback.put("action", action);
            body.put("feedback", feedback);
        }
        return body;
    }

    private JsonNode startPlanning() throws Exception {
        String request = "请在 main 开发 dbt 模型，按门店统计每日退款金额";
        tool("startWorkFlow", Map.of("workflow", "dbt-modeling", "request", request));
        answer("在 main 开发门店每日退款金额模型");
        tool("git_read", Map.of("path", "upstream.sql", "branch", "main"));
        tool("ask_user", Map.of("question", "跨日退款按哪一天？", "options", List.of("退款发生日", "下单日")));
        return send(request, null, null).get("pendingQuestion");
    }

    private JsonNode createDraft(JsonNode q) throws Exception {
        answer("按门店和退款发生日汇总并对账");
        tool("git_begin_edit", Map.of("branch", "main"));
        tool("git_edit", Map.of("operation", "create", "path", "refund_day.sql", "newText", SQL));
        tool("git_edit", Map.of("operation", "create", "path", "refund.yml", "newText", "version: 2\nmodels:\n  - name: refund_day"));
        tool("git_edit", Map.of("operation", "create", "path", "check.sql", "newText",
                "select store_id, day from {{ ref('refund_day') }} group by 1, 2 having count(*) > 1"));
        answer("已写入模型、YAML 和粒度测试；尚未运行 dbt。");
        return send("退款发生日", q, null).get("pendingQuestion");
    }

    @Test
    void resumesAfterRestartThenRevisesReplansAndKeepsDraft() throws Exception {
        JsonNode q = startPlanning();
        assertThat(sourceReads).hasValue(1);
        app.close();
        startApp();
        int beforeResume = prompts.size();
        JsonNode review = createDraft(q);
        assertThat(prompts.get(beforeResume).getInstructions()).last().isInstanceOfSatisfying(ToolResponseMessage.class,
                receipt -> assertThat(receipt.getResponses()).anySatisfy(response -> {
                    assertThat(response.id()).isEqualTo(q.get("toolCallId").asText());
                    assertThat(response.responseData()).isEqualTo("退款发生日");
                }));
        assertThat(review.get("question").asText()).contains("refunded_at", "refund.yml", "check.sql");
        GitChangeSetService changeSetService = app.getBean(GitChangeSetService.class);
        HistoryMessageService historyMessageService = app.getBean(HistoryMessageService.class);
        ChatRunService chatRunService = app.getBean(ChatRunService.class);
        String draftId = changeSetService.getOne(Wrappers.emptyWrapper()).getChangeSetId();
        long messages = historyMessageService.count();
        long runs = chatRunService.count();
        http.perform(post("/api/chat/stream").with(user(USER)).with(csrf()).contentType("application/json")
                .content(JSON.writeValueAsBytes(request("旧反馈", q, null)))).andExpect(status().isConflict());
        assertThat(historyMessageService.count()).isEqualTo(messages);
        assertThat(chatRunService.count()).isEqualTo(runs);
        tool("git_edit", Map.of("operation", "create", "path", "cross_day.sql", "newText",
                "with expected as (select store_id, cast(refunded_at as date) as day, sum(amount) as refunds "
                + "from {{ ref('refunds') }} group by 1, 2) "
                + "select * from expected except select * from {{ ref('refund_day') }}"));
        answer("已补测试草稿");
        JsonNode revised = send("补跨日测试", review, "revise").get("pendingQuestion");
        assertThat(revised.get("question").asText()).contains("cross_day.sql");
        answer("改按下单日统计退款金额");
        answer("使用 upstream.order_date 计算日粒度");
        tool("git_edit", Map.of("operation", "replace", "path", "refund_day.sql", "oldText", "refunded_at", "newText", "order_date"));
        tool("git_edit", Map.of("operation", "replace", "path", "cross_day.sql", "oldText", "refunded_at", "newText", "order_date"));
        answer("已按新口径修改同一份草稿");
        JsonNode replanned = send("改按下单日", revised, "changeSpec").get("pendingQuestion");
        assertThat(replanned.get("question").asText()).contains("order_date", "cross_day.sql");
        assertThat(changeSetService.getOne(Wrappers.emptyWrapper()).getChangeSetId()).isEqualTo(draftId);
        assertThat(send("保留草稿", replanned, "keepDraft").get("text").asText()).contains("已保留草稿");
        assertThat(writes).hasValue(0);
        assertThat(sourceReads).hasValue(1);
        assertThat(script).isEmpty();
    }

    @Test
    void discardedDraftCannotBeReportedAsSaved() throws Exception {
        JsonNode review = createDraft(startPlanning());
        app.getBean(AccountService.class).discardDraft(USER.userId(), SESSION);
        assertThat(send("保留草稿", review, "keepDraft").get("text").asText())
                .contains("当前会话没有待提交的草稿").doesNotContain("已保留草稿");
        assertThat(writes).hasValue(0);
    }

    @Test
    void ordinaryRefundQuestionKeepsTheExistingChatEntryAndNoWorkflow() throws Exception {
        answer("需要做查询的周期是本月。");
        assertThat(send("只解释一下退款金额的含义", null, null).get("text").asText()).contains("本月");
        ToolCallingChatOptions options = (ToolCallingChatOptions) prompts.get(0).getOptions();
        assertThat(options.getToolCallbacks()).map(ToolCallback::getToolDefinition)
                .filteredOn(definition -> "startWorkFlow".equals(definition.name())).singleElement()
                .satisfies(definition -> assertThat(definition.description())
                        .contains("dbt-modeling", "新建或修改 dbt 模型", "一次性指标查询"));
        assertThat(app.getBean(WorkflowStore.class).count()).isZero();
        assertThat(app.getBean(ChatRunService.class).lambdaQuery()
                .eq(ChatRunEntity::getSessionId, SESSION).count()).isOne();
    }

    @Test
    void commitLookupAfterLostResponseNeverResendsWrite() throws Exception {
        JsonNode review = createDraft(startPlanning());
        loseReceipt = true;
        JsonNode lookup = send("提交这版", review, "commit").get("pendingQuestion");
        assertThat(lookup.get("actions").toString()).contains("lookupCommit");
        app.close();
        startApp();
        JsonNode result = send("核对原提交", lookup, "lookupCommit");
        assertThat(result.get("text").asText()).contains(SHA, "https://git.example/commit/", "team/dbt", "main",
                "refund_day.sql", "refund.yml", "check.sql", "本工作流未执行 dbt build");
        assertThat(writes).hasValue(1);
        assertThat(savedFiles.get("refund_day.sql")).isEqualTo(SQL);
        String actual = savedFiles.get("refund_day.sql").replace("{{ ref('refunds') }}", "refunds");
        String fixture = """
                WITH refunds(store_id, order_date, refunded_at, amount) AS (VALUES
                  (1, DATE '2026-03-31', DATE '2026-04-02', 11),
                  (1, DATE '2026-04-02', DATE '2026-04-02', 7),
                  (2, DATE '2026-04-01', DATE '2026-04-02', 4))
                """;
        assertThat(app.getBean(TestSqlMapper.class).selectMaps(fixture + actual + " order by store_id")
                .stream().map(row -> row.get("store_id") + "/" + row.get("day") + "/" + row.get("refunds")))
                .containsExactly("1/2026-04-02/18", "2/2026-04-02/4");
    }
}
