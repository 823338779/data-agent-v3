package com.dataagent.tool.git;

import com.dataagent.model.git.GitChangeSet;
import com.dataagent.model.git.GitChangeSetRepository;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class GitChangeSetNamingContractTest {
    @Test void diffKeepsLegacyKeysAndCharacterLimit() {
        GitChangeSet draft = new GitChangeSet();
        draft.setChangeSetId("change-1");
        draft.setRepositoryName("owner/repo");
        draft.setBranchName("main");
        draft.getFileChangesByPath().put("model.sql", new GitChangeSet.FileChange(null, "", "中".repeat(20000)));
        GitChangeSetRepository repository = new GitChangeSetRepository() {
            public Optional<GitChangeSet> find(UUID userId, String sessionId) { return Optional.of(draft); }
            public void save(UUID userId, GitChangeSet changeSet) { throw new AssertionError("diff must not save"); }
            public void delete(UUID userId, String sessionId) { throw new AssertionError("diff must not delete"); }
        };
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
            GitRepository.RepositorySnapshot snapshot = new GitRepository.RepositorySnapshot(client,
                    new GitRepository.RepositoryBranch("owner/repo", "main"), "commit-1",
                    Map.of("model.sql", new GitChangeSet.FileChange(null, null, "中".repeat(6000))));
            GitRepository.GitRepositoryException failure = assertThrows(GitRepository.GitRepositoryException.class,
                    () -> snapshot.read("model.sql", 1, null));
            assertEquals("LINE_TOO_LONG", failure.code());
        } finally { server.stop(0); }
    }
}
