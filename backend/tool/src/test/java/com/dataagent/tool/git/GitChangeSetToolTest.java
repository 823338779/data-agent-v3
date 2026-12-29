package com.dataagent.tool.git;

import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.git.GitCreateBranchRequest;
import com.dataagent.model.git.GitDiffArguments;
import com.dataagent.model.git.GitRepositoryException;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.dialect.Dialects;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.execution.ToolExecutionException;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

class GitChangeSetToolTest {
    private static final String BASE = "a".repeat(40);
    private static final String COMMIT = "b".repeat(40);
    private static final String MESSAGE = "{\"message\":\"add model\"}";
    private final JsonMapper json = JsonMapper.builder().build();
    private final AccountToolContext account = new AccountToolContext(UUID.randomUUID(), "org/repo", "token", 1, null);
    private final ToolContext context = new ToolContext(GitToolContext.forTurn(account, "session"));
    private final InMemoryGitChangeSetRepository store = new InMemoryGitChangeSetRepository();
    private final GitChangeSetService service = new GitChangeSetService(store);
    private final AtomicInteger posts = new AtomicInteger();
    private HttpServer server;
    private GitRepositoryFactory repositories;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String root = "/api/v1/repos/org/repo/";
        server.createContext(root + "branches/main", exchange -> respond(exchange, 200, "{\"commit\":{\"id\":\"" + BASE + "\"}}"));
        server.createContext(root + "git/trees/", exchange -> respond(exchange, 200, "{\"tree\":[],\"truncated\":false}"));
        server.start();
        repositories = new GitRepositoryFactory(new GiteaClient("http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1"), store);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void anonymousReadOmitsAuthorizationAndCannotWriteToGitea() {
        server.createContext("/api/v1/repos/org/repo/branches", exchange -> {
            if (!"GET".equals(exchange.getRequestMethod())) posts.incrementAndGet();
            int status = exchange.getRequestHeaders().containsKey("Authorization") ? 401 : 200;
            respond(exchange, status, "[{\"name\":\"main\"}]");
        });
        server.createContext("/api/v1/repos/org/repo/contents", exchange -> {
            posts.incrementAndGet();
            respond(exchange, 403, "{}");
        });
        AccountToolContext anonymous = new AccountToolContext(account.userId(), "org/repo", null, 1, null);
        ToolContext turn = new ToolContext(GitToolContext.forTurn(anonymous, "session"));
        GitRepository repo = GitToolContext.from(turn).repository(repositories);
        assertEquals("main", repo.branches(1).data().branches().get(0));
        assertEquals(BASE, json.readTree(new GitListTool(repositories).call("{}", turn)).path("commitSha").asString());
        assertEquals("BRANCH_FORBIDDEN", assertThrows(GitRepositoryException.class, () ->
                repo.createBranch(new GitCreateBranchRequest("org/repo", "main", "new"))).code());
        createDraft();
        assertEquals("COMMIT_REJECTED", assertThrows(GitRepositoryException.class, () ->
                service.commit("session", repo, "test")).code());
        assertEquals("DRAFT", json.readTree(new GitDiffTool(service).call("{}", turn)).path("status").asString());
        assertEquals(0, posts.get());
    }

    @Test
    void emptyGiteaTreeAllowsDiscoveryAndFirstDraftFile() {
        server.createContext("/api/v1/repos/org/repo/git/trees/" + BASE, exchange -> respond(exchange, 200,
                "{\"tree\":null,\"truncated\":false,\"page\":1,\"total_count\":0}"));
        GitListTool list = new GitListTool(repositories);
        GitReadTool read = new GitReadTool(repositories);
        String file = "{\"path\":\"model.sql\"}";

        JsonNode root = json.readTree(list.call("{}", context));
        assertEquals(BASE, root.path("commitSha").asString());
        assertEquals(json.readTree("[]"), root.at("/data/entries"));
        JsonNode search = json.readTree(new GitSearchTool(repositories).call("{\"query\":\"select\"}", context));
        assertEquals(json.readTree("[]"), search.at("/data/matches"));
        ToolExecutionException missing = assertThrows(ToolExecutionException.class, () -> read.call(file, context));
        assertEquals("NOT_FOUND", json.readTree(missing.getCause().getMessage()).path("code").asString());

        createDraft();
        assertEquals("model.sql", json.readTree(list.call("{}", context)).at("/data/entries/0/path").asString());
        assertEquals("select 1", json.readTree(read.call(file, context)).at("/data/lines/0/text").asString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"total_count\":0}", "{\"tree\":null,\"total_count\":1}",
            "{\"tree\":null,\"total_count\":0,\"truncated\":true}"})
    void incompleteTreeIsNotAnEmptyBranch(String body) {
        server.createContext("/api/v1/repos/org/repo/git/trees/" + BASE, exchange -> respond(exchange, 200, body));
        GitListTool list = new GitListTool(repositories);
        ToolExecutionException failure = assertThrows(ToolExecutionException.class, () -> list.call("{}", context));
        assertEquals("REPOSITORY_UNAVAILABLE", json.readTree(failure.getCause().getMessage()).path("code").asString());
    }

    @Test
    void editSchemaDescribesTheTextRequiredByEachOperation() {
        JsonNode schema = json.readTree(new GitEditTool(service, repositories).getToolDefinition().inputSchema());
        assertEquals(json.readTree("[\"create\",\"replace\",\"delete\"]"), schema.at("/properties/operation/enum"));
        assertEquals(1, schema.at("/properties/oldText/minLength").asInt());
        assertTrue(schema.at("/properties/oldText/description").asString().contains("replace"));
        String newText = schema.at("/properties/newText/description").asString();
        assertTrue(newText.contains("create") && newText.contains("replace"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            false | {"operation":"create","path":"dbt_project.yml"}
            false | {"operation":"create","path":"model.sql","newText":null}
            false | {"operation":"replace","path":"model.sql"}
            false | {"operation":"replace","path":"model.sql","newText":"select 2"}
            false | {"operation":"replace","path":"model.sql","oldText":"select 1"}
            false | {"operation":"replace","path":"model.sql","oldText":"","newText":"select 2"}
            true  | {"operation":"create","path":"model.sql","newText":""}
            true  | {"operation":"replace","path":"model.sql","oldText":"select 1","newText":"select 2"}
            true  | {"operation":"replace","path":"model.sql","oldText":"select 1","newText":""}
            true  | {"operation":"delete","path":"model.sql"}
            """)
    void editSchemaRequiresTextByOperation(boolean valid, String input) {
        String definition = new GitEditTool(service, repositories).getToolDefinition().inputSchema();
        Schema schema = SchemaRegistry.withDefaultDialect(Dialects.getDraft202012()).getSchema(definition);
        assertEquals(valid, schema.validate(json.readTree(input)).isEmpty());
    }

    @Test
    void missingEditTextIsReportedBeforeReadingGitAndLeavesDraftIntact() {
        createDraft();
        String draft = new GitDiffTool(service).call("{}", context);
        server.createContext("/api/v1/repos/org/repo/git/trees/" + BASE, exchange -> respond(exchange, 500, "{}"));
        GitEditTool edit = new GitEditTool(service, repositories);
        ToolExecutionException create = assertThrows(ToolExecutionException.class, () -> edit.call("""
                {"operation":"create","path":".gitkeep_test.txt"}
                """, context));
        JsonNode error = json.readTree(create.getCause().getMessage());
        assertEquals("INVALID_ARGUMENT", error.path("code").asString());
        assertEquals(json.readTree("[\"newText\"]"), error.path("missingFields"));

        ToolExecutionException replace = assertThrows(ToolExecutionException.class, () -> edit.call("""
                {"operation":"replace","path":"model.sql"}
                """, context));
        assertEquals(json.readTree("[\"oldText\",\"newText\"]"),
                json.readTree(replace.getCause().getMessage()).path("missingFields"));
        assertEquals(draft, new GitDiffTool(service).call("{}", context));
    }

    @Test
    void retryShowsAllRequiredFieldsOnlyToTheAgentThatMissedThem() {
        createDraft();
        try (AnnotationConfigApplicationContext spring = new AnnotationConfigApplicationContext()) {
            spring.registerBean(GitChangeSetService.class, () -> service);
            spring.registerBean(GitRepositoryFactory.class, () -> repositories);
            spring.register(GitEditTool.class);
            spring.refresh();
            GitEditTool edit = spring.getBean(GitEditTool.class);
            String original = edit.getToolDefinition().inputSchema();

            assertThrows(ToolExecutionException.class, () -> edit.call("""
                    {"operation":"replace","path":"model.sql","oldText":"select 1"}
                    """, context));
            JsonNode retry = json.readTree(edit.getToolDefinition().inputSchema());
            assertEquals(Set.of("operation", "path", "oldText", "newText"),
                    retry.path("required").valueStream().map(JsonNode::asString).collect(Collectors.toSet()));
            assertEquals(json.readTree("[\"replace\"]"), retry.at("/properties/operation/enum"));
            assertEquals(original, spring.getBean(GitEditTool.class).getToolDefinition().inputSchema());

            edit.call("""
                    {"operation":"replace","path":"model.sql","oldText":"select 1","newText":"select 2"}
                    """, context);
            assertEquals(original, edit.getToolDefinition().inputSchema());
            assertEquals("select 2", store.find(account.userId(), "session").orElseThrow()
                    .getFileChangesByPath().get("model.sql").currentContent());

            assertThrows(ToolExecutionException.class, () -> edit.call("""
                    {"operation":"create","path":"dbt_project.yml"}
                    """, context));
            JsonNode create = json.readTree(edit.getToolDefinition().inputSchema());
            assertEquals(Set.of("operation", "path", "newText"),
                    create.path("required").valueStream().map(JsonNode::asString).collect(Collectors.toSet()));
            assertEquals(json.readTree("[\"create\"]"), create.at("/properties/operation/enum"));
        }
    }

    @Test
    void explicitEmptyTextCreatesAFileAndDeleteNeedsOnlyItsPath() {
        new GitBeginEditTool(service, repositories).call("{}", context);
        GitEditTool edit = new GitEditTool(service, repositories);
        edit.call("""
                {"operation":"create","path":"model.sql","newText":""}
                """, context);
        assertEquals("", store.find(account.userId(), "session").orElseThrow()
                .getFileChangesByPath().get("model.sql").currentContent());
        edit.call("""
                {"operation":"delete","path":"model.sql"}
                """, context);
        assertTrue(service.diff("session", account.userId(), null).diffs().isEmpty());
    }

    @Test
    void preservesDraftAndCommitReceipts() {
        server.createContext("/api/v1/repos/org/repo/contents", exchange -> {
            posts.incrementAndGet();
            respond(exchange, 201, "{\"commit\":{\"sha\":\"" + COMMIT + "\",\"html_url\":\"https://git.test/commit\"}}");
        });
        createDraft();
        GitDiffTool diffTool = new GitDiffTool(service);
        assertEquals("model.sql", diffTool.execute(new GitDiffArguments(null), context).diffs().get(0).path());
        JsonNode diff = json.readTree(diffTool.call("{}", context));
        assertEquals("org/repo", diff.path("repository").asString());
        assertEquals("main", diff.path("branch").asString());
        assertEquals(BASE, diff.path("baseCommitSha").asString());
        assertTrue(diff.path("committedSha").isNull());
        assertTrue(diff.path("commitUrl").isNull());
        assertEquals("model.sql", diff.at("/diffs/0/path").asString());
        assertEquals("create", diff.at("/diffs/0/operation").asString());
        assertTrue(diff.at("/diffs/0/diff").asString().contains("+select 1"));
        assertEquals(json.readTree("false"), diff.at("/diffs/0/truncated"));
        GitCommitTool commit = new GitCommitTool(service, repositories);
        JsonNode committed = json.readTree(commit.call(MESSAGE, context));
        assertEquals("COMMITTED", committed.path("status").asString());
        assertEquals(COMMIT, committed.path("committedSha").asString());
        assertEquals("https://git.test/commit", committed.path("commitUrl").asString());
        assertEquals("model.sql", committed.at("/files/0/path").asString());
        assertEquals(committed, json.readTree(commit.call(MESSAGE, context)));
        assertEquals(1, posts.get());
    }

    @Test
    void distinguishesFileAndDraftDiscard() {
        createDraft();
        GitDiscardTool discard = new GitDiscardTool(service);
        JsonNode single = json.readTree(discard.call("{\"path\":\"model.sql\"}", context));
        assertTrue(single.has("changeSetId"));
        assertTrue(single.path("files").isEmpty());
        assertEquals(json.readTree("{\"message\":\"已放弃草稿，远端未改变。\"}"), json.readTree(discard.call("{}", context)));
        assertTrue(store.find(account.userId(), "session").isEmpty());
    }

    @Test
    void rejectionKeepsDraftAndWorkflowError() {
        server.createContext("/api/v1/repos/org/repo/contents", exchange -> respond(exchange, 409, "{}"));
        createDraft();
        GitCommitTool commit = new GitCommitTool(service, repositories);
        ToolExecutionException failure = assertThrows(ToolExecutionException.class, () -> commit.call(MESSAGE, context));
        JsonNode rejected = json.readTree(failure.getCause().getMessage());
        assertEquals("COMMIT_REJECTED", rejected.path("code").asString());
        assertTrue(rejected.path("message").asString().contains("HTTP 409"));
        assertEquals("DRAFT", json.readTree(new GitDiffTool(service).call("{}", context)).path("status").asString());
    }

    private void createDraft() {
        String begin = new GitBeginEditTool(service, repositories).call("{}", context);
        String edit = new GitEditTool(service, repositories).call(
                "{\"path\":\"model.sql\",\"operation\":\"create\",\"newText\":\"select 1\"}", context);
        assertEquals(json.readTree(begin).path("changeSetId"), json.readTree(edit).path("changeSetId"));
        assertEquals("create", json.readTree(edit).at("/files/0/operation").asString());
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        try (exchange) {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }
}
