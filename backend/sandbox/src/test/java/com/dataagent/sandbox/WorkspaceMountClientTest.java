package com.dataagent.sandbox;

import com.dataagent.model.sandbox.SandboxMountProperties;
import com.dataagent.model.sandbox.SandboxStsCredentials;
import com.dataagent.model.sandbox.WorkspaceMountLease;
import com.dataagent.model.sandbox.WorkspaceSessionLockState;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class WorkspaceMountClientTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private HttpServer server;
    private WorkspaceMountClient client;
    private volatile int nextStatus = 200;
    private volatile String nextBody = "{}";
    private volatile JsonNode lastRequestBody;
    private volatile String lastPath;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::serve);
        server.start();
        SandboxMountProperties properties = new SandboxMountProperties();
        properties.setRequestTimeoutSeconds(5);
        properties.setFlushTimeoutSeconds(5);
        client = new WorkspaceMountClient(
                HttpClient.newHttpClient(),
                URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                properties);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void mountsAndReturnsLease() throws Exception {
        UUID userId = UUID.randomUUID();
        UUID runId = UUID.randomUUID();
        nextStatus = 200;
        nextBody = JSON.writeValueAsString(Map.of("runId", runId.toString(), "hostPath", "/var/lib/sandbox-mount/runs/" + runId + "/mnt"));
        SandboxStsCredentials creds = new SandboxStsCredentials("AKIA", "SECRET", "TOKEN", Instant.now().plusSeconds(3600));

        WorkspaceMountLease lease = client.mount(userId, "chat_01", runId, creds, deadline());

        assertEquals(runId, lease.runId());
        assertEquals("/var/lib/sandbox-mount/runs/" + runId + "/mnt", lease.hostPath());
        assertEquals("/v1/mounts", lastPath);
        assertEquals(userId.toString(), lastRequestBody.path("userId").asString());
        assertEquals("chat_01", lastRequestBody.path("sessionId").asString());
        assertEquals("TOKEN", lastRequestBody.at("/credentials/sessionToken").asString());
    }

    @Test
    void throwsConflictExceptionWhenSessionLocked() {
        nextStatus = 409;
        nextBody = "{\"error\":\"session locked\"}";
        SandboxStsCredentials creds = new SandboxStsCredentials("AKIA", "SECRET", "TOKEN", Instant.now().plusSeconds(3600));
        assertThrows(WorkspaceMountConflictException.class,
                () -> client.mount(UUID.randomUUID(), "chat_01", UUID.randomUUID(), creds, deadline()));
    }

    @Test
    void unmountsAndThrowsOnWritebackError() throws Exception {
        UUID runId = UUID.randomUUID();
        nextStatus = 200;
        nextBody = "{\"status\":\"UNMOUNTED\"}";
        client.unmount(runId, deadline());
        assertEquals("/v1/mounts/" + runId + "/unmount", lastPath);

        nextStatus = 500;
        nextBody = "{\"error\":\"vfs writeback failed\"}";
        assertThrows(IllegalStateException.class, () -> client.unmount(runId, deadline()));

        nextStatus = 404;
        nextBody = "{\"error\":\"unknown runId\"}";
        assertThrows(IllegalStateException.class, () -> client.unmount(runId, deadline()));
    }

    @Test
    void rejectsInvalidSessionId() {
        SandboxStsCredentials creds = new SandboxStsCredentials("AKIA", "SECRET", "TOKEN", Instant.now().plusSeconds(3600));
        assertThrows(IllegalArgumentException.class,
                () -> client.mount(UUID.randomUUID(), "../escape", UUID.randomUUID(), creds, deadline()));
        assertThrows(IllegalArgumentException.class,
                () -> client.sessionStatus(UUID.randomUUID(), "bad/session"));
    }

    @Test
    void queriesSessionStatus() {
        UUID userId = UUID.randomUUID();
        nextStatus = 200;
        nextBody = "{\"state\":\"RECOVERY_REQUIRED\",\"runId\":\"11111111-1111-1111-1111-111111111111\"}";
        assertEquals(WorkspaceSessionLockState.RECOVERY_REQUIRED, client.sessionStatus(userId, "chat_01"));
        assertEquals("/v1/sessions/" + userId + "/chat_01/status", lastPath);

        nextBody = "{\"state\":\"FREE\",\"runId\":null}";
        assertEquals(WorkspaceSessionLockState.FREE, client.sessionStatus(userId, "chat_01"));
    }

    private long deadline() {
        return System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    }

    private void serve(HttpExchange exchange) throws IOException {
        lastPath = exchange.getRequestURI().getPath();
        byte[] req = exchange.getRequestBody().readAllBytes();
        lastRequestBody = req.length == 0 ? JSON.createObjectNode() : JSON.readTree(req);
        byte[] resp = nextBody.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(nextStatus, resp.length);
        exchange.getResponseBody().write(resp);
        exchange.close();
    }
}
