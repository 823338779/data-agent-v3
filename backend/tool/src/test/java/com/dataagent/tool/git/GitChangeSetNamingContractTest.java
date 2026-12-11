package com.dataagent.tool.git;

import com.dataagent.model.git.GitRepositoryBranch;
import com.dataagent.model.git.GitRepositoryException;
import com.dataagent.model.git.GitFileChange;

import com.dataagent.model.git.GitChangeSet;
import com.dataagent.model.git.GitChangeSetRepository;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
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
        Map<String, Object> result = new GitChangeSetService(repository).diff("session-1", UUID.randomUUID(), null);
        Map<?, ?> diff = (Map<?, ?>) ((List<?>) result.get("diffs")).get(0);
        assertEquals(Boolean.TRUE, diff.get("truncated"));
        assertEquals(16384, ((String) diff.get("diff")).length());
        assertEquals("owner/repo", result.get("repository"));
        assertEquals("main", result.get("branch"));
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
            GitRepositorySnapshot snapshot = new GitRepositorySnapshot(client,
                    new GitRepositoryBranch("owner/repo", "main"), "commit-1",
                    Map.of("model.sql", new GitFileChange(null, null, "中".repeat(6000))));
            GitRepositoryException failure = assertThrows(GitRepositoryException.class,
                    () -> snapshot.read("model.sql", 1, null));
            assertEquals("LINE_TOO_LONG", failure.code());
        } finally { server.stop(0); }
    }
}
