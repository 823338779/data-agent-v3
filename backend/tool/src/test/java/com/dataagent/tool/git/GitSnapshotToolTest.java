package com.dataagent.tool.git;

import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.git.GitChangeSet;
import com.dataagent.model.git.GitReadArguments;
import com.dataagent.model.git.GitFileChange;
import com.dataagent.tool.git.helpers.GitChangeSetService;
import com.dataagent.tool.git.helpers.GitRepositorySnapshot;
import com.dataagent.tool.git.helpers.GitToolContext;
import com.dataagent.tool.git.helpers.GiteaClient;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.execution.ToolExecutionException;
import org.junit.jupiter.api.function.Executable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;

import static org.junit.jupiter.api.Assertions.*;

class GitSnapshotToolTest {
    private static final String HEAD = "a".repeat(40);
    private static final String READ = "{\"path\":\"model.sql\"}";
    private final JsonMapper json = JsonMapper.builder().build();
    private final AccountToolContext account = new AccountToolContext(UUID.randomUUID(), "org/repo", "token", 1, null);
    private final ToolContext context = GitTestContext.forAccount(account);
    private final InMemoryGitChangeSetRepository store = new InMemoryGitChangeSetRepository();
    private HttpServer server;
    private GitChangeSetService git;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String root = "/api/v1/repos/org/repo/";
        server.createContext(root + "branches/main", ex -> respond(ex, "{\"commit\":{\"id\":\"" + HEAD + "\"}}"));
        ArrayNode entries = json.createArrayNode();
        for (int i = 0; i <= 50; i++) {
            entries.addObject().put("mode", "100644").put("sha", HEAD).put("path", i == 50 ? "model.sql" : "file" + i);
        }
        server.createContext(root + "git/trees/", ex -> respond(ex, "{\"tree\":" + entries + ",\"truncated\":false}"));
        server.createContext(root + "raw/model.sql", ex -> respond(ex, "前一行\nselect 1\n后一行\n" + "x\n".repeat(198)));
        server.start();
        git = new GitChangeSetService(store, new GiteaClient("http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1"));
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void schemasDescribePaginationAndSearchConstraints() {
        JsonNode read = json.readTree(new GitReadTool(git).getToolDefinition().inputSchema());
        assertEquals(1, read.at("/properties/startLine/minimum").asInt());
        assertTrue(read.at("/properties/startLine/description").asString().contains("nextLine"));
        assertTrue(read.at("/properties/endLine/description").asString().contains("startLine"));
        JsonNode search = json.readTree(new GitSearchTool(git).getToolDefinition().inputSchema());
        assertEquals(1, search.at("/properties/query/minLength").asInt());
        assertEquals(256, search.at("/properties/query/maxLength").asInt());
        assertEquals(json.readTree("[\"content\",\"path\"]"), search.at("/properties/target/enum"));
        assertEquals("content", search.at("/properties/target/default").asString());
        assertEquals(0, search.at("/properties/offset/minimum").asInt());
        assertTrue(search.at("/properties/offset/description").asString().contains("nextOffset"));
    }

    @Test
    void gitFailuresKeepTheirOriginalCause() {
        GitListTool list = new GitListTool(git);
        GitReadTool read = new GitReadTool(git);
        ToolContext empty = new ToolContext(java.util.Map.of());
        assertEquals("MISSING_TOOL_CONTEXT", error(() -> read.call("{")).path("code").asString());
        assertEquals("MISSING_TOOL_CONTEXT", error(() -> list.call("{}", empty)).path("code").asString());
        assertEquals("INVALID_ARGUMENT", error(() -> read.call("{", empty)).path("code").asString());
        JsonNode badOffset = error(() -> list.call("{\"offset\":\"1\"}", context));
        assertEquals("INVALID_ARGUMENT", badOffset.path("code").asString());
        assertFalse(badOffset.has("missingFields"));
        assertFalse(badOffset.has("repository"));
        assertEquals("INVALID_ARGUMENT", error(() -> list.call("{} {}", context)).path("code").asString());
        JsonNode missingFile = error(() -> read.call("{\"path\":\"absent\"}", context));
        assertEquals("NOT_FOUND", missingFile.path("code").asString());
        assertEquals(HEAD, missingFile.path("commitSha").asString());
        assertEquals("org/repo", missingFile.path("repository").asString());
        assertEquals("main", missingFile.path("branch").asString());
        assertEquals("INVALID_PATH", error(() -> read.call("{}", context)).path("code").asString());
    }

    private JsonNode error(Executable call) {
        ToolExecutionException failure = assertThrows(ToolExecutionException.class, call);
        return json.readTree(failure.getCause().getMessage());
    }

    @Test
    void typedSnapshotEntries() {
        GitReadTool read = new GitReadTool(git);
        assertEquals("model.sql", read.execute(new GitReadArguments("model.sql", null, null), context).data().path());
        GitRepositorySnapshot snapshot = git.snapshot(GitToolContext.from(context));
        assertEquals(1, snapshot.read("model.sql", 1, null).data().lines().get(0).line());
        assertEquals("model.sql", snapshot.search("model.sql", "path", null, 0).data().matches().get(0).path());
    }

    @Test
    void preservesRemoteDraftAndPagination() {
        GitListTool list = new GitListTool(git);
        JsonNode firstList = json.readTree(list.call("{}", context));
        assertEquals(50, firstList.at("/data/nextOffset").asInt());
        assertEquals(HEAD, firstList.path("commitSha").asString());
        assertFalse(firstList.has("baseCommitSha"));
        assertFalse(firstList.has("view"));
        JsonNode lastList = json.readTree(list.call("{\"offset\":50}", context));
        assertTrue(lastList.at("/data/nextOffset").isNull());
        assertEquals(json.readTree("{\"path\":\"model.sql\",\"type\":\"file\"}"), lastList.at("/data/entries/0"));

        GitReadTool read = new GitReadTool(git);
        JsonNode firstRead = json.readTree(read.call(READ, context));
        assertEquals(201, firstRead.at("/data/nextLine").asInt());
        assertEquals(201, firstRead.at("/data/totalLines").asInt());
        JsonNode lastRead = json.readTree(read.call("{\"path\":\"model.sql\",\"startLine\":201}", context));
        assertTrue(lastRead.at("/data/nextLine").isNull());
        assertEquals(201, lastRead.at("/data/lines/0/line").asInt());

        saveDraft("draft text");
        JsonNode draft = json.readTree(read.call(READ, context));
        assertFalse(draft.has("commitSha"));
        assertEquals("draft", draft.path("view").asString());
        assertEquals(HEAD, draft.path("baseCommitSha").asString());
        assertEquals("draft text", draft.at("/data/lines/0/text").asString());
    }

    @Test
    void distinguishesPathAndContentMatches() {
        GitSearchTool search = new GitSearchTool(git);
        JsonNode byPath = json.readTree(search.call("{\"target\":\"path\",\"query\":\"model\"}", context));
        assertEquals(1, byPath.at("/data/matches/0").size());
        assertEquals("model.sql", byPath.at("/data/matches/0/path").asString());
        JsonNode byContent = json.readTree(search.call("{\"path\":\"model.sql\",\"query\":\"select\"}", context));
        assertEquals(2, byContent.at("/data/matches/0/line").asInt());
        assertEquals("前一行", byContent.at("/data/matches/0/before").asString());
        assertEquals("后一行", byContent.at("/data/matches/0/after").asString());
        assertTrue(byContent.at("/data/nextOffset").isNull());
        assertFalse(byContent.path("data").has("suggestedPath"));
        JsonNode miss = json.readTree(search.call("{\"path\":\"model.sql\",\"query\":\"model.sql\"}", context));
        assertEquals("model.sql", miss.at("/data/suggestedPath").asString());
    }

    @Test
    void resumingEditsKeepsTheOriginalBlobAndRevertingRemovesTheChange() {
        GitEditTool edit = new GitEditTool(git);
        edit.call("""
                {"path":"model.sql","edits":[{"startLine":2,"endLine":2,"newText":"select 2"}]}
                """, context);
        ToolContext resumed = GitTestContext.forAccount(account);
        GitFileChange change = store.find(account.userId(), "session").orElseThrow().getFileChangesByPath().get("model.sql");
        assertEquals(HEAD, change.originalBlobSha());
        assertTrue(change.originalContent().contains("select 1"));
        assertEquals("select 2", json.readTree(new GitReadTool(git).call(READ, resumed)).at("/data/lines/1/text").asString());
        edit.call("""
                {"path":"model.sql","edits":[{"startLine":2,"endLine":2,"newText":"select 1"}]}
                """, resumed);
        assertTrue(json.readTree(new GitDiffTool(git).call("{}", resumed)).path("diffs").isEmpty());
    }

    @Test
    void binaryTailInvalidatesSearchMatchesFromEarlierLines() {
        saveDraft("select 1\nsecond line\n" + "x".repeat(8192) + "\0");
        JsonNode search = json.readTree(new GitSearchTool(git).call("""
                {"path":"model.sql","query":"select"}
                """, context));
        assertTrue(search.at("/data/matches").isEmpty());
        assertEquals("NOT_TEXT", error(() -> new GitReadTool(git).call(READ, context)).path("code").asString());
    }

    @Test
    void countsEscapedUtf8BytesInSearchPage() {
        saveDraft(("中\"".repeat(60) + "\n").repeat(20));
        String query = "{\"path\":\"model.sql\",\"query\":\"中\"}";
        JsonNode page = json.readTree(new GitSearchTool(git).call(query, context));
        assertEquals(16, page.at("/data/nextOffset").asInt());
        assertFalse(page.at("/data/matches/0").has("before"));
    }

    private void saveDraft(String text) {
        GitChangeSet draft = new GitChangeSet();
        draft.setRepositoryName("org/repo");
        draft.setBranchName("main");
        draft.setBaseCommitSha(HEAD);
        draft.getFileChangesByPath().put("model.sql", new GitFileChange(HEAD, "original", text));
        store.save(account.userId(), draft);
    }

    private static void respond(HttpExchange exchange, String body) throws IOException {
        try (exchange) {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }
}
