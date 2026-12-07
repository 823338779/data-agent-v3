package com.dataagent.app.tool.git;

import com.dataagent.tool.git.GitBranchesTool;
import com.dataagent.tool.git.GitChangeSetService;
import com.dataagent.tool.git.GitCommitTool;
import com.dataagent.tool.git.GitDiffTool;
import com.dataagent.tool.git.GitDiscardTool;
import com.dataagent.tool.git.GitReadTool;
import com.dataagent.tool.git.GitRepositoryFactory;
import com.dataagent.tool.git.GitToolContext;
import com.dataagent.tool.git.GiteaClient;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.agent.ToolCallRequestContext;
import com.dataagent.model.git.GitChangeSet;
import com.dataagent.persistence.service.GitChangeSetStore;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class GitAccountContextTest {
    @Test
    void invalidTokenNeverEntersAReceiptOrFreezesAnUnsentCommit() {
        UUID user = UUID.randomUUID();
        String secret = "secret-first-line\nsecret-second-line";
        AccountToolContext account = new AccountToolContext(user, "team/shared", secret, 2, null);
        GiteaClient client = spy(new GiteaClient("http://127.0.0.1:1/api/v1"));
        GitChangeSetStore store = mock(GitChangeSetStore.class);
        ToolContext context = new ToolContext(GitToolContext.forTurn(account, "session"));
        assertThat(context.getContext()).containsEntry(ToolCallRequestContext.SESSION_ID, "session");
        verify(client, never()).forToken(anyString());
        GitChangeSet draft = draft("session", "a".repeat(40));
        when(store.find(user, "session")).thenReturn(Optional.of(draft));
        assertThatThrownBy(() -> new GitCommitTool(new GitChangeSetService(store), new GitRepositoryFactory(client, store)).call("{\"message\":\"update\"}", context))
                .hasMessageContaining("INVALID_TOKEN").hasMessageNotContaining("secret-first-line")
                .hasMessageNotContaining("secret-second-line");
        assertThat(draft.getStatus()).isEqualTo(GitChangeSet.Status.DRAFT);
        verify(store, never()).save(any(), any());
    }

    @Test
    void concurrentAccountsUseTheirOwnTokenForBranchesReadsAndCommitsInTheSameRepository() throws Exception {
        List<String> requests = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String sha = "a".repeat(40);
        server.createContext("/api/v1/repos/team/shared/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                requests.add(exchange.getRequestHeaders().getFirst("Authorization") + " " + exchange.getRequestMethod() + " " + path);
                boolean post = "POST".equals(exchange.getRequestMethod());
                String body = post ? "{\"commit\":{\"sha\":\"" + sha + "\",\"html_url\":\"https://git.example/commit\"}}"
                        : path.endsWith("/branches") ? "[{\"name\":\"main\"}]"
                        : path.contains("/branches/") ? "{\"commit\":{\"id\":\"" + sha + "\"}}"
                        : path.contains("/git/trees/") ? "{\"tree\":[{\"path\":\"guide.txt\",\"mode\":\"100644\",\"sha\":\"" + sha + "\"}]}"
                        : "hello";
                exchange.getRequestBody().readAllBytes();
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(post ? 201 : 200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            GiteaClient base = spy(new GiteaClient("http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1").forToken("unused-global-token"));
            GitChangeSetStore store = mock(GitChangeSetStore.class);
            GitRepositoryFactory repositories = new GitRepositoryFactory(base, store);
            GitCommitTool commit = new GitCommitTool(new GitChangeSetService(store), repositories);
            List<CompletableFuture<Void>> calls = List.of("alice", "bob").stream().map(name -> {
                UUID user = UUID.randomUUID();
                AccountToolContext account = new AccountToolContext(user, "team/shared", name + "-token", 1, null);
                GitChangeSet draft = draft(name, sha);
                when(store.find(user, name)).thenReturn(Optional.empty()).thenReturn(Optional.of(draft));
                ToolContext context = new ToolContext(GitToolContext.forTurn(account, name));
                return CompletableFuture.runAsync(() -> {
                    assertThat(new GitBranchesTool(repositories).call("{}", context)).contains("main");
                    assertThat(new GitReadTool(repositories).call("{\"branch\":\"main\",\"path\":\"guide.txt\"}", context)).contains("hello");
                    assertThat(new GitReadTool(repositories).call("{\"branch\":\"main\",\"path\":\"guide.txt\"}", context)).contains("updated");
                    assertThat(commit.call("{\"message\":\"update\"}", context)).contains("COMMITTED");
                });
            }).toList();
            CompletableFuture.allOf(calls.toArray(CompletableFuture[]::new)).join();
            for (String name : List.of("alice", "bob")) {
                verify(base).forToken(name + "-token");
                assertThat(requests).contains("token " + name + "-token GET /api/v1/repos/team/shared/branches",
                        "token " + name + "-token GET /api/v1/repos/team/shared/raw/guide.txt",
                        "token " + name + "-token POST /api/v1/repos/team/shared/contents");
            }
            assertThat(requests).noneMatch(value -> value.contains("unused-global-token"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void modelCannotOverrideBoundRepositoryAndLocalDraftToolsWorkWithoutCredentials() {
        UUID user = UUID.randomUUID();
        AccountToolContext account = new AccountToolContext(user, null, null, 0, "凭据不可用");
        GiteaClient client = spy(new GiteaClient("http://127.0.0.1:1/api/v1"));
        GitChangeSetStore store = mock(GitChangeSetStore.class);
        ToolContext context = new ToolContext(GitToolContext.forTurn(account, "session"));
        assertThatThrownBy(() -> new GitBranchesTool(new GitRepositoryFactory(client, store)).call("{\"repository\":\"someone/else\"}", context))
                .hasMessageContaining("INVALID_ARGUMENT");
        when(store.find(user, "session")).thenReturn(Optional.of(draft("session", "a".repeat(40))));
        GitChangeSetService service = new GitChangeSetService(store);
        assertThat(new GitDiffTool(service).call("{}", context)).contains("guide.txt");
        assertThat(new GitDiscardTool(service).call("{}", context)).contains("已放弃草稿");
        verify(store).delete(user, "session");
        verify(client, never()).forToken(anyString());
    }

    private static GitChangeSet draft(String session, String sha) {
        GitChangeSet draft = new GitChangeSet();
        draft.setSessionId(session);
        draft.setId(UUID.randomUUID().toString());
        draft.setRepository("team/shared");
        draft.setBranch("main");
        draft.setBaseCommitSha(sha);
        draft.getFiles().put("guide.txt", new GitChangeSet.FileChange(sha, "hello", "updated"));
        return draft;
    }

    @Test
    void branchesCannotUseGlobalCredentialsWithoutAccountContext() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            try (exchange) {
                byte[] body = "[]".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            GiteaClient client = new GiteaClient("http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1").forToken("global-secret");
            GitBranchesTool tool = new GitBranchesTool(new GitRepositoryFactory(client, mock(GitChangeSetStore.class)));
            assertThatThrownBy(() -> tool.call("{\"repository\":\"team/docs\"}", new ToolContext(Map.of())))
                    .hasMessageContaining("MISSING_TOOL_CONTEXT");
            assertThat(requests).hasValue(0);
        } finally {
            server.stop(0);
        }
    }
}
