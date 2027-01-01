package com.dataagent.app.sandbox;

import com.dataagent.model.account.AccountException;
import com.dataagent.model.sandbox.SandboxMountProperties;
import com.dataagent.model.sandbox.SandboxStorageProperties;
import com.dataagent.sandbox.WorkspaceMountClient;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import software.amazon.awssdk.services.s3.model.ObjectVersion;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class SandboxWorkspaceCleanerTest {
    private final SandboxS3Stub s3 = new SandboxS3Stub();
    private final SandboxFileStore store = new SandboxFileStore(s3.client(), new SandboxStorageProperties());
    private HttpServer mountServer;
    private SandboxWorkspaceCleaner cleaner;
    private volatile String sessionState = "FREE";

    @BeforeEach
    void start() throws IOException {
        mountServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mountServer.createContext("/", this::serve);
        mountServer.start();
        SandboxMountProperties props = new SandboxMountProperties();
        props.setRequestTimeoutSeconds(5);
        WorkspaceMountClient client = new WorkspaceMountClient(
                HttpClient.newHttpClient(),
                URI.create("http://127.0.0.1:" + mountServer.getAddress().getPort()),
                props);
        StaticListableBeanFactory factory = new StaticListableBeanFactory();
        factory.addBean("mountClient", client);
        cleaner = new SandboxWorkspaceCleaner(factory.getBeanProvider(WorkspaceMountClient.class), store);
    }

    @AfterEach
    void stop() {
        mountServer.stop(0);
    }

    @Test
    void deletesWorkspaceWhenSessionIsFree() {
        UUID user = UUID.randomUUID();
        s3.versions.add(ObjectVersion.builder().key(user + "/chat_01/workspaces/a.csv").versionId("v1").build());

        cleaner.cleanBeforeSessionDelete(user, "chat_01");

        assertTrue(s3.versions.isEmpty());
    }

    @Test
    void rejectsWith409WhenSessionIsActiveOrRecoveryRequired() {
        UUID user = UUID.randomUUID();
        s3.versions.add(ObjectVersion.builder().key(user + "/chat_01/workspaces/a.csv").versionId("v1").build());

        for (String locked : new String[]{"ACTIVE", "RECOVERY_REQUIRED"}) {
            sessionState = locked;
            AccountException error = assertThrows(AccountException.class,
                    () -> cleaner.cleanBeforeSessionDelete(user, "chat_01"));
            assertEquals(409, error.httpStatus());
            assertEquals("WORKSPACE_LOCKED", error.code());
        }
        assertEquals(1, s3.versions.size());
    }

    @Test
    void throws503WhenMinioDeletionFails() {
        UUID user = UUID.randomUUID();
        s3.versions.add(ObjectVersion.builder().key(user + "/chat_01/workspaces/a.csv").versionId("v1").build());
        s3.failDeleteObjects = true;

        AccountException error = assertThrows(AccountException.class,
                () -> cleaner.cleanBeforeSessionDelete(user, "chat_01"));
        assertEquals(503, error.httpStatus());
        assertEquals("WORKSPACE_CLEANUP_FAILED", error.code());
    }

    private void serve(HttpExchange exchange) throws IOException {
        byte[] resp = ("{\"state\":\"" + sessionState + "\",\"runId\":null}").getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200, resp.length);
        exchange.getResponseBody().write(resp);
        exchange.close();
    }
}
