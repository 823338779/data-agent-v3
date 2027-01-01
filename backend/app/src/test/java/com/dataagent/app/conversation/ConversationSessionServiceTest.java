package com.dataagent.app.conversation;

import com.dataagent.app.sandbox.SandboxFileStore;
import com.dataagent.app.sandbox.SandboxS3Stub;
import com.dataagent.app.sandbox.SandboxWorkspaceCleaner;
import com.dataagent.model.account.AccountException;
import com.dataagent.model.account.AccountIdentity;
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
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ConversationSessionServiceTest {
    private final SandboxS3Stub s3 = new SandboxS3Stub();
    private final StubChatSessionPersistenceService sessionPersistence = new StubChatSessionPersistenceService();
    private HttpServer mountServer;
    private ConversationSessionService service;
    private volatile String sessionState = "FREE";

    @BeforeEach
    void start() throws IOException {
        mountServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mountServer.createContext("/", this::serve);
        mountServer.start();
        SandboxMountProperties mountProps = new SandboxMountProperties();
        mountProps.setRequestTimeoutSeconds(5);
        WorkspaceMountClient mountClient = new WorkspaceMountClient(
                HttpClient.newHttpClient(),
                URI.create("http://127.0.0.1:" + mountServer.getAddress().getPort()),
                mountProps);
        StaticListableBeanFactory mountFactory = new StaticListableBeanFactory();
        mountFactory.addBean("mountClient", mountClient);
        SandboxWorkspaceCleaner cleaner = new SandboxWorkspaceCleaner(
                mountFactory.getBeanProvider(WorkspaceMountClient.class),
                new SandboxFileStore(s3.client(), new SandboxStorageProperties()));
        StaticListableBeanFactory beanFactory = new StaticListableBeanFactory();
        beanFactory.addBean("sandboxWorkspaceCleaner", cleaner);
        service = new ConversationSessionService(
                new StubUserAccountPersistenceService(),
                sessionPersistence,
                new StubChatRunPersistenceService(),
                null,
                null,
                null,
                new StubGitChangeSetPersistenceService(),
                null,
                beanFactory.getBeanProvider(SandboxWorkspaceCleaner.class));
    }

    @AfterEach
    void stop() {
        mountServer.stop(0);
    }

    @Test
    void retainsSessionRowWhenWorkspaceLockedOrCleanupFails() {
        UUID userId = UUID.randomUUID();
        s3.versions.add(ObjectVersion.builder().key(userId + "/chat_01/workspaces/a.csv").versionId("v1").build());

        sessionState = "RECOVERY_REQUIRED";
        AccountException locked = assertThrows(AccountException.class,
                () -> service.deleteIdleConversation(new AccountIdentity(userId), "chat_01"));
        assertEquals(409, locked.httpStatus());
        assertTrue(sessionPersistence.deletedSessions.isEmpty());
        assertEquals(1, s3.versions.size());

        sessionState = "FREE";
        s3.failDeleteObjects = true;
        AccountException failed = assertThrows(AccountException.class,
                () -> service.deleteIdleConversation(new AccountIdentity(userId), "chat_01"));
        assertEquals(503, failed.httpStatus());
        assertTrue(sessionPersistence.deletedSessions.isEmpty());
    }

    @Test
    void deletesSessionRowAfterWorkspaceCleanupSucceeds() {
        UUID userId = UUID.randomUUID();
        s3.versions.add(ObjectVersion.builder().key(userId + "/chat_01/workspaces/a.csv").versionId("v1").build());

        service.deleteIdleConversation(new AccountIdentity(userId), "chat_01");

        assertTrue(s3.versions.isEmpty());
        assertEquals(List.of(userId + ":chat_01"), sessionPersistence.deletedSessions);
    }

    private void serve(HttpExchange exchange) throws IOException {
        byte[] resp = ("{\"state\":\"" + sessionState + "\",\"runId\":null}").getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200, resp.length);
        exchange.getResponseBody().write(resp);
        exchange.close();
    }
}
