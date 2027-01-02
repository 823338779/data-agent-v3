package com.dataagent.tool.git;

import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.git.GitCreateBranchRequest;
import com.dataagent.model.git.GitDiffArguments;
import com.dataagent.model.git.GitRepositoryException;
import com.dataagent.tool.git.helpers.GitChangeSetService;
import com.dataagent.tool.git.helpers.GitToolContext;
import com.dataagent.tool.git.helpers.GiteaClient;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.dialect.Dialects;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.execution.ToolExecutionException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

class GitChangeSetToolTest {
    private static final String BASE = "a".repeat(40);
    private static final String COMMIT = "b".repeat(40);
    private static final String MESSAGE = "{\"message\":\"add model\"}";
    private final JsonMapper json = JsonMapper.builder().build();
    private final AccountToolContext account = new AccountToolContext(UUID.randomUUID(), "org/repo", "token", 1, null);
    private final ToolContext context = GitTestContext.forAccount(account);
    private final InMemoryGitChangeSetRepository store = new InMemoryGitChangeSetRepository();
    private GitChangeSetService service;
    private final AtomicInteger posts = new AtomicInteger();
    private HttpServer server;
    private GiteaClient gitea;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String root = "/api/v1/repos/org/repo/";
        server.createContext(root + "branches/main", exchange -> respond(exchange, 200, "{\"commit\":{\"id\":\"" + BASE + "\"}}"));
        server.createContext(root + "git/trees/", exchange -> respond(exchange, 200, "{\"tree\":[],\"truncated\":false}"));
        server.start();
        gitea = new GiteaClient("http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1");
        service = new GitChangeSetService(store, gitea);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void editsLoadTheDraftOncePerOperationAndReuseTheBaseTree() {
        AtomicInteger trees = new AtomicInteger();
        server.createContext("/api/v1/repos/org/repo/git/trees/" + BASE, exchange -> {
            trees.incrementAndGet();
            respond(exchange, 200, "{\"tree\":[],\"truncated\":false}");
        });
        JsonNode created = createDraft();
        assertEquals(1, store.reads);
        String edited = new GitEditTool(service).call("""
                {"path":"model.sql","edits":[{"startLine":1,"endLine":1,"newText":"select 2"}]}
                """, context);
        assertEquals(created.path("changeSetId"), json.readTree(edited).path("changeSetId"));
        assertEquals(2, store.reads);
        assertEquals(1, trees.get());
    }

    @Test
    void batchUsesOriginalLinesAndPreservesLineEndings() {
        new GitCreateTool(service).call("""
                {"path":"model.sql","content":"a\\r\\nb\\r\\nb\\r\\nd"}
                """, context);
        new GitEditTool(service).call("""
                {"path":"model.sql","edits":[
                  {"startLine":2,"endLine":2,"newText":"x\\ny"},
                  {"startLine":5,"endLine":4,"newText":"end"},
                  {"startLine":1,"endLine":0,"newText":"first"},
                  {"startLine":4,"endLine":4,"newText":""}
                ]}
                """, context);
        assertEquals("first\r\na\r\nx\r\ny\r\nb\r\nend", store.find(account.userId(), "session").orElseThrow()
                .getFileChangesByPath().get("model.sql").currentContent());
    }

    @Test
    void failedFirstEditLeavesNoDraft() {
        ToolExecutionException failure = assertThrows(ToolExecutionException.class, () -> new GitDeleteTool(service).call("""
                {"path":"missing.sql"}
                """, context));
        assertEquals("NOT_FOUND", json.readTree(failure.getCause().getMessage()).path("code").asString());
        assertTrue(store.find(account.userId(), "session").isEmpty());
    }

    @Test
    void editAfterCommitStartsANewDraftOnTheCommittedVersion() {
        server.createContext("/api/v1/repos/org/repo/contents", exchange ->
                respond(exchange, 201, "{\"commit\":{\"sha\":\"" + COMMIT + "\",\"html_url\":\"https://git.test/commit\"}}"));
        JsonNode first = createDraft();
        new GitCommitTool(service).call(MESSAGE, context);
        JsonNode next = json.readTree(new GitCreateTool(service).call("""
                {"path":"next.sql","content":"select 2"}
                """, context));
        assertNotEquals(first.path("changeSetId"), next.path("changeSetId"));
        assertEquals(COMMIT, next.path("baseCommitSha").asString());
        assertEquals("next.sql", next.at("/files/0/path").asString());
    }

    @Test
    void editCannotReplaceADraftWithAnUnconfirmedCommit() {
        server.createContext("/api/v1/repos/org/repo/contents", exchange -> respond(exchange, 500, "{}"));
        JsonNode first = createDraft();
        assertThrows(ToolExecutionException.class, () -> new GitCommitTool(service).call(MESSAGE, context));
        ToolExecutionException failure = assertThrows(ToolExecutionException.class, () -> new GitDeleteTool(service).call("""
                {"path":"model.sql"}
                """, context));
        assertEquals("CHANGE_SET_FROZEN", json.readTree(failure.getCause().getMessage()).path("code").asString());
        JsonNode diff = json.readTree(new GitDiffTool(service).call("{}", context));
        assertEquals("SUBMITTING", diff.path("status").asString());
        assertEquals(first.path("changeSetId"), diff.path("changeSetId"));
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
        ToolContext turn = GitTestContext.forAccount(anonymous);
        assertEquals("main", gitea.branches(anonymous, 1).data().branches().get(0));
        assertEquals(BASE, json.readTree(new GitListTool(service).call("{}", turn)).path("commitSha").asString());
        assertEquals("BRANCH_FORBIDDEN", assertThrows(GitRepositoryException.class, () ->
                gitea.createBranch(anonymous, new GitCreateBranchRequest("org/repo", "main", "new"))).code());
        createDraft();
        assertEquals("COMMIT_REJECTED", assertThrows(GitRepositoryException.class, () ->
                service.commit(GitToolContext.from(turn), "test")).code());
        assertEquals("DRAFT", json.readTree(new GitDiffTool(service).call("{}", turn)).path("status").asString());
        assertEquals(0, posts.get());
    }

    @Test
    void emptyGiteaTreeAllowsDiscoveryAndFirstDraftFile() {
        server.createContext("/api/v1/repos/org/repo/git/trees/" + BASE, exchange -> respond(exchange, 200,
                "{\"tree\":null,\"truncated\":false,\"page\":1,\"total_count\":0}"));
        GitListTool list = new GitListTool(service);
        GitReadTool read = new GitReadTool(service);
        String file = "{\"path\":\"model.sql\"}";

        JsonNode root = json.readTree(list.call("{}", context));
        assertEquals(BASE, root.path("commitSha").asString());
        assertEquals(json.readTree("[]"), root.at("/data/entries"));
        JsonNode search = json.readTree(new GitSearchTool(service).call("{\"query\":\"select\"}", context));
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
        GitListTool list = new GitListTool(service);
        ToolExecutionException failure = assertThrows(ToolExecutionException.class, () -> list.call("{}", context));
        assertEquals("REPOSITORY_UNAVAILABLE", json.readTree(failure.getCause().getMessage()).path("code").asString());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            false | {"path":"model.sql"}
            false | {"path":"model.sql","edits":[{"endLine":1,"newText":"x"}]}
            false | {"path":"model.sql","edits":[{"startLine":1,"newText":"x"}]}
            false | {"path":"model.sql","edits":[{"startLine":1,"endLine":1}]}
            true  | {"path":"model.sql","edits":[{"startLine":1,"endLine":0,"newText":"x"}]}
            true  | {"path":"model.sql","edits":[{"startLine":1,"endLine":1,"newText":""}]}
            """)
    void editSchemaRequiresCompleteLineEdits(boolean valid, String input) {
        String definition = new GitEditTool(service).getToolDefinition().inputSchema();
        Schema schema = SchemaRegistry.withDefaultDialect(Dialects.getDraft202012()).getSchema(definition);
        assertEquals(valid, schema.validate(json.readTree(input)).isEmpty());
    }

    @Test
    void missingContentDoesNotCreateADraft() {
        ToolExecutionException failure = assertThrows(ToolExecutionException.class, () -> new GitCreateTool(service).call("""
                {"path":"model.sql"}
                """, context));
        JsonNode error = json.readTree(failure.getCause().getMessage());
        assertEquals("INVALID_ARGUMENT", error.path("code").asString());
        assertEquals(json.readTree("[\"content\"]"), error.path("missingFields"));
        assertEquals(0, store.reads);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "[]", "[null]",
            "[{\"startLine\":1,\"endLine\":1}]",
            "[{\"startLine\":1,\"newText\":\"x\"}]",
            "[{\"startLine\":0,\"endLine\":1,\"newText\":\"x\"}]",
            "[{\"startLine\":3,\"endLine\":1,\"newText\":\"x\"}]",
            "[{\"startLine\":1,\"endLine\":4,\"newText\":\"x\"}]",
            "[{\"startLine\":1,\"endLine\":2,\"newText\":\"\"},{\"startLine\":2,\"endLine\":3,\"newText\":\"x\"}]",
            "[{\"startLine\":1,\"endLine\":3,\"newText\":\"\"},{\"startLine\":2,\"endLine\":1,\"newText\":\"x\"}]",
            "[{\"startLine\":2,\"endLine\":1,\"newText\":\"a\"},{\"startLine\":2,\"endLine\":1,\"newText\":\"b\"}]"
    })
    void invalidBatchLeavesDraftIntact(String edits) {
        new GitCreateTool(service).call("""
                {"path":"model.sql","content":"a\\nb\\nc\\n"}
                """, context);
        ToolExecutionException failure = assertThrows(ToolExecutionException.class, () -> new GitEditTool(service)
                .call("{\"path\":\"model.sql\",\"edits\":" + edits + "}", context));
        assertEquals("INVALID_ARGUMENT", json.readTree(failure.getCause().getMessage()).path("code").asString());
        assertEquals("a\nb\nc\n", store.find(account.userId(), "session").orElseThrow()
                .getFileChangesByPath().get("model.sql").currentContent());
    }

    @Test
    void insertIntoEmptyFileThenReplaceRangeAndKeepFinalNewline() {
        new GitCreateTool(service).call("""
                {"path":"model.sql","content":""}
                """, context);
        GitEditTool edit = new GitEditTool(service);
        edit.call("""
                {"path":"model.sql","edits":[{"startLine":1,"endLine":0,"newText":"a\\nb\\nc\\n"}]}
                """, context);
        edit.call("""
                {"path":"model.sql","edits":[{"startLine":2,"endLine":3,"newText":"last"}]}
                """, context);
        assertEquals("a\nlast\n", store.find(account.userId(), "session").orElseThrow()
                .getFileChangesByPath().get("model.sql").currentContent());
        edit.call("""
                {"path":"model.sql","edits":[{"startLine":1,"endLine":2,"newText":""}]}
                """, context);
        assertEquals("", store.find(account.userId(), "session").orElseThrow()
                .getFileChangesByPath().get("model.sql").currentContent());
        new GitDeleteTool(service).call("""
                {"path":"model.sql"}
                """, context);
        assertTrue(service.diff(GitToolContext.from(context), null).diffs().isEmpty());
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
        GitCommitTool commit = new GitCommitTool(service);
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
        GitCommitTool commit = new GitCommitTool(service);
        ToolExecutionException failure = assertThrows(ToolExecutionException.class, () -> commit.call(MESSAGE, context));
        JsonNode rejected = json.readTree(failure.getCause().getMessage());
        assertEquals("COMMIT_REJECTED", rejected.path("code").asString());
        assertTrue(rejected.path("message").asString().contains("HTTP 409"));
        assertEquals("DRAFT", json.readTree(new GitDiffTool(service).call("{}", context)).path("status").asString());
    }

    private JsonNode createDraft() {
        String edit = new GitCreateTool(service).call(
                "{\"path\":\"model.sql\",\"content\":\"select 1\"}", context);
        JsonNode draft = json.readTree(edit);
        assertEquals("DRAFT", draft.path("status").asString());
        assertEquals(BASE, draft.path("baseCommitSha").asString());
        assertEquals("create", draft.at("/files/0/operation").asString());
        return draft;
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        try (exchange) {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }
}
