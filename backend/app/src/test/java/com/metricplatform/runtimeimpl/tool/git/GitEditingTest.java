package com.metricplatform.runtimeimpl.tool.git;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import com.metricplatform.runtimeimpl.account.AccountToolContext;
import java.util.concurrent.atomic.AtomicInteger;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.metricplatform.runtimeimpl.agent.ToolCallRequestContext;
import com.metricplatform.runtimeimpl.persistence.entity.GitChangeSetEntity;
import com.metricplatform.runtimeimpl.persistence.entity.GitFileChangeEntity;
import com.metricplatform.runtimeimpl.persistence.mapper.GitChangeSetMapper;
import com.metricplatform.runtimeimpl.persistence.service.GitFileChangeService;
import com.metricplatform.runtimeimpl.persistence.service.ChatSessionService;
import com.metricplatform.runtimeimpl.persistence.service.GitChangeSetStore;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.execution.ToolExecutionException;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class GitEditingTest {
    private static final UUID USER = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final String BASE = "a".repeat(40), COMMIT = "b".repeat(40), BLOB = "c".repeat(40);
    private static final ObjectMapper JSON = new ObjectMapper();
    private HttpServer server;
    private AnnotationConfigApplicationContext app;
    private GitChangeSetStore store;
    private final Map<String, GitChangeSetEntity> rows = new LinkedHashMap<>();
    private final Map<String, List<GitFileChangeEntity>> fileRows = new LinkedHashMap<>();
    private final Map<String, String> files = new LinkedHashMap<>();
    private final AtomicInteger posts = new AtomicInteger();
    private JsonNode submitted;
    private int writeStatus = 201;
    private boolean committed;
    private boolean failCommittedSave;
    private boolean wrongCommitContents;
    private boolean remoteMoved;
    private int receiptPage = 1;

    @BeforeEach
    void setup() throws Exception {
        files.put("guide.txt", "hello\r\nkeep\r\n");
        files.put("delete.txt", "remove\n");
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/repos/team/docs/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                String query = exchange.getRequestURI().getRawQuery();
                int status = 200;
                Object body;
                if (exchange.getRequestMethod().equals("POST")) {
                    posts.incrementAndGet();
                    submitted = JSON.readTree(exchange.getRequestBody());
                    status = writeStatus;
                    committed = status == 201 || status == 500;
                    body = Map.of("commit", Map.of("sha", COMMIT, "html_url", "https://git.example/commit/" + COMMIT));
                } else if (path.endsWith("/branches/main")) {
                    body = Map.of("commit", Map.of("id", committed || remoteMoved ? COMMIT : BASE));
                } else if (path.contains("/git/trees/")) {
                    boolean after = path.endsWith(COMMIT) && committed;
                    Map<String, String> content = after ? finalFiles() : files;
                    body = Map.of("tree", content.keySet().stream().filter(p -> !p.contains("/"))
                            .map(p -> Map.of("path", p, "mode", "100644", "sha", BLOB)).toList());
                } else if (path.contains("/raw/")) {
                    String file = path.substring(path.indexOf("/raw/") + 5);
                    body = (query.contains(COMMIT) && committed ? finalFiles() : files).get(file);
                    if (body == null) { status = 404; body = "missing"; }
                } else if (path.endsWith("/commits")) {
                    int page = Integer.parseInt(query.substring(query.lastIndexOf("page=") + 5));
                    body = committed && page == receiptPage ? List.of(Map.of("sha", COMMIT, "html_url", "https://git.example/commit/" + COMMIT,
                            "commit", Map.of("message", submitted.path("message").asText()),
                            "parents", List.of(Map.of("sha", BASE)))) : List.of();
                    if (page < receiptPage) {
                        body = java.util.Collections.nCopies(receiptPage == 11 ? 30 : 1, Map.of("commit", Map.of("message", "other")));
                        exchange.getResponseHeaders().add("Link", "<http://127.0.0.1/commits?page=" + (page + 1) + ">; rel=\"next\"");
                    }
                } else { status = 404; body = "missing"; }
                byte[] bytes = body instanceof String text ? text.getBytes(StandardCharsets.UTF_8) : JSON.writeValueAsBytes(body);
                exchange.sendResponseHeaders(status, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        GitChangeSetMapper mapper = mock(GitChangeSetMapper.class);
        when(mapper.find(any(), any())).thenAnswer(call -> rows.get(call.getArgument(1)));
        when(mapper.insert(any(GitChangeSetEntity.class))).thenAnswer(call -> {
            GitChangeSetEntity value = call.getArgument(0);
            rows.put(value.getSessionId(), value);
            return 1;
        });
        when(mapper.updateChangeSet(any())).thenAnswer(call -> {
            GitChangeSetEntity value = call.getArgument(0);
            if (failCommittedSave && "COMMITTED".equals(value.getStatus())) {
                failCommittedSave = false;
                throw new IllegalStateException("database unavailable after remote commit");
            }
            return rows.replace(value.getSessionId(), value) == null ? 0 : 1;
        });
        doAnswer(call -> {
            fileRows.remove(call.getArgument(1));
            rows.remove(call.getArgument(1));
            return null;
        }).when(mapper).deleteForSession(any(), any());
        GitFileChangeService fileChanges = mock(GitFileChangeService.class);
        when(fileChanges.find(any(), any())).thenAnswer(call -> fileRows.getOrDefault(call.getArgument(1), List.of()));
        doAnswer(call -> { fileRows.remove(call.getArgument(1)); return null; }).when(fileChanges).deleteForSession(any(), any());
        when(fileChanges.saveBatch(anyList())).thenAnswer(call -> {
            List<GitFileChangeEntity> entries = call.getArgument(0);
            for (GitFileChangeEntity file : entries) {
                fileRows.computeIfAbsent(file.getSessionId(), key -> new java.util.ArrayList<>()).add(file);
            }
            return true;
        });
        ChatSessionService sessions = mock(ChatSessionService.class);
        when(sessions.lock(eq(USER), anyString())).thenReturn(true);
        store = new GitChangeSetStore(mapper, fileChanges, sessions);
        app = new AnnotationConfigApplicationContext();
        app.setEnvironment(new MockEnvironment().withProperty("app.chat.gitea.api-url",
                "http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1"));
        app.registerBean(GitChangeSetStore.class, () -> store);
        app.scan("com.metricplatform.runtimeimpl.tool.git");
        app.refresh();
    }

    @AfterEach
    void close() { if (app != null) app.close(); if (server != null) server.stop(0); }

    @Test
    void editsPersistAcrossTurnsAndAllReadersSeeDraftIncludingNewDirectories() {
        ToolContext first = turn("one");
        call("git_begin_edit", Map.of("branch", "main"), first);
        call("git_edit", Map.of("path", "guide.txt", "operation", "replace", "oldText", "hello", "newText", "你好"), first);
        call("git_edit", Map.of("path", "new/nested.txt", "operation", "create", "newText", "你好\n"), first);
        call("git_edit", Map.of("path", "delete.txt", "operation", "delete"), first);
        ToolContext next = turn("one");
        assertThat(call("git_read", target("path", "guide.txt"), next)).contains("你好", "draft", BASE);
        assertThat(call("git_list", target(), next)).contains("new").doesNotContain("delete.txt");
        assertThat(call("git_list", target("path", "new"), next)).contains("new/nested.txt");
        assertThat(call("git_search", target("query", "你好"), next)).contains("guide.txt", "new/nested.txt");
        assertThat(call("git_diff", Map.of("path", "guide.txt"), next)).contains("-hello", "+你好");
        assertThat(store.find(USER, "one").orElseThrow().getFiles().get("guide.txt").currentContent()).isEqualTo("你好\r\nkeep\r\n");
        assertThat(call("git_read", target("path", "guide.txt"), turn("other"))).contains("hello").doesNotContain("你好");
    }

    @Test
    void rejectsNonUniqueReplacementAndDiscardsChangesWithoutWritingRemote() {
        ToolContext turn = turn("one");
        call("git_begin_edit", target(), turn);
        assertThatThrownBy(() -> call("git_edit", Map.of("path", "guide.txt", "operation", "replace", "oldText", "e", "newText", "x"), turn))
                .isInstanceOf(ToolExecutionException.class).hasMessageContaining("REPLACE_NOT_UNIQUE");
        assertThat(store.find(USER, "one").orElseThrow().getFiles()).isEmpty();
        call("git_edit", Map.of("path", "empty.txt", "operation", "create", "newText", ""), turn);
        assertThat(call("git_read", target("path", "empty.txt"), turn)).contains("totalLines");
        call("git_discard", Map.of("path", "empty.txt"), turn);
        assertThat(call("git_list", target(), turn)).doesNotContain("empty.txt");
        call("git_discard", Map.of(), turn);
        assertThat(store.find(USER, "one")).isEmpty();
        assertThat(posts).hasValue(0);
    }

    @Test
    void commitsAllFilesOnceAndRepeatedCommitReturnsSavedResult() {
        ToolContext turn = turn("one");
        call("git_begin_edit", target(), turn);
        call("git_edit", Map.of("path", "guide.txt", "operation", "replace", "oldText", "hello", "newText", "updated"), turn);
        call("git_edit", Map.of("path", "empty.txt", "operation", "create", "newText", ""), turn);
        call("git_edit", Map.of("path", "delete.txt", "operation", "delete"), turn);
        assertThat(call("git_commit", Map.of("message", "更新说明"), turn)).contains(COMMIT, "COMMITTED");
        assertThat(submitted.path("branch").asText()).isEqualTo("main");
        assertThat(submitted.has("new_branch")).isFalse();
        assertThat(submitted.path("files")).hasSize(3);
        assertThat(submitted.path("files").get(0).path("sha").asText()).isEqualTo(BLOB);
        assertThat(new String(Base64.getDecoder().decode(submitted.path("files").get(0).path("content").asText()), StandardCharsets.UTF_8))
                .isEqualTo("updated\r\nkeep\r\n");
        assertThat(call("git_read", target("path", "guide.txt"), turn)).contains("updated", COMMIT).doesNotContain("draft");
        assertThat(call("git_commit", Map.of("message", "再次提交"), turn("one"))).contains(COMMIT);
        assertThat(posts).hasValue(1);
    }

    @Test
    void conflictKeepsDraftAndUnknownResultIsReconciledWithoutAnotherPost() {
        ToolContext turn = turn("one");
        call("git_begin_edit", target(), turn);
        call("git_edit", Map.of("path", "guide.txt", "operation", "replace", "oldText", "hello", "newText", "updated"), turn);
        writeStatus = 409;
        assertThatThrownBy(() -> call("git_commit", Map.of("message", "update"), turn)).hasMessageContaining("COMMIT_REJECTED");
        assertThat(store.find(USER, "one").orElseThrow().getStatus().name()).isEqualTo("DRAFT");
        writeStatus = 500;
        assertThatThrownBy(() -> call("git_commit", Map.of("message", "update"), turn)).hasMessageContaining("COMMIT_UNKNOWN");
        assertThat(store.find(USER, "one").orElseThrow().getStatus().name()).isEqualTo("SUBMITTING");
        assertThatThrownBy(() -> call("git_discard", Map.of(), turn)).hasMessageContaining("SUBMITTING");
        assertThat(call("git_commit", Map.of("message", "ignored"), turn("one"))).contains(COMMIT, "COMMITTED");
        assertThat(posts).hasValue(2);
    }

    @Test
    void committedWriteWithLostLocalReceiptIsRecoveredAcrossTurns() {
        ToolContext turn = turn("one");
        call("git_begin_edit", target(), turn);
        call("git_edit", Map.of("path", "guide.txt", "operation", "replace", "oldText", "hello", "newText", "updated"), turn);
        failCommittedSave = true;
        assertThatThrownBy(() -> call("git_commit", Map.of("message", "update"), turn)).hasMessageContaining("database unavailable");
        assertThat(store.find(USER, "one").orElseThrow().getStatus().name()).isEqualTo("SUBMITTING");
        assertThat(call("git_commit", Map.of("message", "ignored"), turn("one"))).contains("COMMITTED", COMMIT);
        assertThat(posts).hasValue(1);
    }

    @Test
    void matchingMarkerWithWrongFileContentsDoesNotConfirmOrRepeatTheWrite() {
        ToolContext turn = turn("one");
        call("git_begin_edit", target(), turn);
        call("git_edit", Map.of("path", "guide.txt", "operation", "replace", "oldText", "hello", "newText", "updated"), turn);
        writeStatus = 500;
        assertThatThrownBy(() -> call("git_commit", Map.of("message", "update"), turn)).hasMessageContaining("COMMIT_UNKNOWN");
        wrongCommitContents = true;
        assertThatThrownBy(() -> call("git_commit", Map.of("message", "update"), turn("one"))).hasMessageContaining("COMMIT_UNKNOWN");
        assertThat(posts).hasValue(1);
    }

    @Test
    void discardThenBeginUsesFreshBranchEvenWhenTheTurnPreviouslyReadOldCode() {
        ToolContext turn = turn("one");
        call("git_read", target("path", "guide.txt"), turn);
        call("git_begin_edit", target(), turn);
        remoteMoved = true;
        call("git_discard", Map.of(), turn);
        assertThat(call("git_begin_edit", target(), turn)).contains(COMMIT).doesNotContain(BASE);
    }

    @Test
    void editsCanReturnToOriginalAndNewFilesCanBeDeletedWithoutLeavingChanges() {
        ToolContext turn = turn("one");
        call("git_begin_edit", target(), turn);
        call("git_edit", Map.of("path", "guide.txt", "operation", "delete"), turn);
        call("git_edit", Map.of("path", "guide.txt", "operation", "create", "newText", files.get("guide.txt")), turn);
        call("git_edit", Map.of("path", "new.txt", "operation", "create", "newText", ""), turn);
        call("git_edit", Map.of("path", "new.txt", "operation", "delete"), turn);
        assertThat(store.find(USER, "one").orElseThrow().getFiles()).isEmpty();
        assertThatThrownBy(() -> call("git_commit", Map.of("message", "nothing"), turn)).hasMessageContaining("NO_CHANGES");
        assertThat(posts).hasValue(0);
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 11})
    void recoveryFollowsPaginationEvenWhenServerClampsPageSizeOrCommitIsOlder(int page) {
        ToolContext turn = turn("one");
        call("git_begin_edit", target(), turn);
        call("git_edit", Map.of("path", "guide.txt", "operation", "replace", "oldText", "hello", "newText", "updated"), turn);
        writeStatus = 500;
        assertThatThrownBy(() -> call("git_commit", Map.of("message", "update"), turn)).hasMessageContaining("COMMIT_UNKNOWN");
        receiptPage = page;
        assertThat(call("git_commit", Map.of("message", "ignored"), turn("one"))).contains("COMMITTED", COMMIT);
        assertThat(posts).hasValue(1);
    }

    @Test
    void archivedRepositoryRejectionKeepsAnEditableDraft() {
        ToolContext turn = turn("one");
        call("git_begin_edit", target(), turn);
        call("git_edit", Map.of("path", "guide.txt", "operation", "replace", "oldText", "hello", "newText", "updated"), turn);
        writeStatus = 423;
        assertThatThrownBy(() -> call("git_commit", Map.of("message", "update"), turn)).hasMessageContaining("COMMIT_REJECTED");
        assertThat(store.find(USER, "one").orElseThrow().getStatus().name()).isEqualTo("DRAFT");
    }

    @Test
    void rejectsTurningABaseFileIntoADirectoryInOneBatchAndReservedGitPaths() {
        ToolContext turn = turn("one");
        call("git_begin_edit", target(), turn);
        call("git_edit", Map.of("path", "guide.txt", "operation", "delete"), turn);
        assertThatThrownBy(() -> call("git_edit", Map.of("path", "guide.txt/nested.txt", "operation", "create", "newText", "new"), turn))
                .hasMessageContaining("WRONG_TYPE");
        assertThatThrownBy(() -> call("git_edit", Map.of("path", ".git/config", "operation", "create", "newText", "new"), turn))
                .hasMessageContaining("INVALID_PATH");
        assertThat(store.find(USER, "one").orElseThrow().getFiles()).containsOnlyKeys("guide.txt");
    }

    private ToolContext turn(String session) {
        // 每轮新建上下文；从持久化行重新组装修改集，避免用对象引用掩盖未保存的修改。
        AccountToolContext account = new AccountToolContext(USER, "team/docs", "test-token", 1, null);
        return new ToolContext(Map.of(ToolCallRequestContext.SESSION_ID, session, AccountToolContext.KEY, account,
                GiteaTool.REPOSITORY_CONTEXT_KEY, new GitRepository(app.getBean(GiteaClient.class), account,
                        () -> store.find(USER, session).orElse(null))));
    }

    private String call(String name, Map<String, Object> args, ToolContext context) {
        ToolCallback tool = app.getBeansOfType(ToolCallback.class).values().stream()
                .filter(t -> t.getToolDefinition().name().equals(name)).findFirst().orElseThrow();
        try { return tool.call(JSON.writeValueAsString(args), context); }
        catch (java.io.IOException failure) { throw new AssertionError(failure); }
    }

    private static Map<String, Object> target(String... extra) {
        Map<String, Object> result = new LinkedHashMap<>(Map.of("branch", "main"));
        for (int i = 0; i < extra.length; i += 2) result.put(extra[i], extra[i + 1]);
        return result;
    }

    private Map<String, String> finalFiles() {
        Map<String, String> result = new LinkedHashMap<>(files);
        for (JsonNode file : submitted.path("files")) {
            String path = file.path("path").asText();
            if (file.path("operation").asText().equals("delete")) result.remove(path);
            else result.put(path, new String(Base64.getDecoder().decode(file.path("content").asText()), StandardCharsets.UTF_8));
        }
        if (wrongCommitContents) result.put("guide.txt", "unrelated content\n");
        return result;
    }
}
