package com.dataagent.tool.git;

import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.git.GitDiffResponse;
import com.dataagent.model.git.GitRepositoryBranch;
import com.dataagent.model.git.GitRepositoryException;
import com.dataagent.model.git.GitFileChange;

import com.dataagent.model.git.GitChangeSet;
import com.dataagent.model.git.GitChangeSetRepository;
import com.dataagent.tool.git.helpers.GitChangeSetService;
import com.dataagent.tool.git.helpers.GitRepositorySnapshot;
import com.dataagent.tool.git.helpers.GitToolContext;
import com.dataagent.tool.git.helpers.GiteaClient;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class GitChangeSetNamingContractTest {
    @Test void diffKeepsLegacyKeysAndCharacterLimit() {
        GitChangeSet draft = new GitChangeSet();
        draft.setChangeSetId("change-1");
        draft.setRepositoryName("owner/repo");
        draft.setBranchName("main");
        draft.getFileChangesByPath().put("model.sql", new GitFileChange(null, "", "中".repeat(20000)));
        GitChangeSetRepository repository = new DiffGitChangeSetRepository(draft);
        AccountToolContext account = new AccountToolContext(UUID.randomUUID(), "owner/repo", null, 1, null);
        GitToolContext turn = new GitToolContext(account, "session-1", null);
        GitDiffResponse result = new GitChangeSetService(repository, new GiteaClient("http://127.0.0.1:1/api/v1")).diff(turn, null);
        assertTrue(result.diffs().get(0).truncated());
        assertEquals(16384, result.diffs().get(0).diff().length());
        assertEquals("owner/repo", result.changeSet().repository());
        assertEquals("main", result.changeSet().branch());
    }

    @Test void readRejectsLineExceedingUtf8Limit() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            byte[] body = "{\"tree\":[],\"truncated\":false}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (java.io.OutputStream output = exchange.getResponseBody()) { output.write(body); }
        });
        server.start();
        try {
            GiteaClient client = new GiteaClient("http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1");
            GitRepositorySnapshot base = new GitRepositorySnapshot(client, new GitRepositoryBranch("owner/repo", "main"), "commit-1");
            GitRepositorySnapshot snapshot = new GitRepositorySnapshot(base,
                    Map.of("model.sql", new GitFileChange(null, null, "中".repeat(6000))));
            GitRepositoryException failure = assertThrows(GitRepositoryException.class,
                    () -> snapshot.read("model.sql", 1, null));
            assertEquals("LINE_TOO_LONG", failure.code());
        } finally { server.stop(0); }
    }
}
