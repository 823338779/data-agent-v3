package com.dataagent.app.conversation;

import com.dataagent.app.sandbox.SandboxFileStore;
import com.dataagent.app.sandbox.SandboxS3Stub;
import com.dataagent.app.sandbox.SandboxWorkspaceCleaner;
import com.dataagent.model.account.AccountException;
import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.sandbox.SandboxStorageProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import software.amazon.awssdk.services.s3.model.ObjectVersion;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ConversationSessionServiceTest {
    private final SandboxS3Stub s3 = new SandboxS3Stub();
    private final StubChatSessionPersistenceService sessionPersistence = new StubChatSessionPersistenceService();
    private ConversationSessionService service;

    @BeforeEach
    void setUp() {
        SandboxWorkspaceCleaner cleaner = new SandboxWorkspaceCleaner(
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

    @Test
    void retainsSessionRowWhenCleanupFails() {
        UUID userId = UUID.randomUUID();
        s3.versions.add(ObjectVersion.builder().key(userId + "/chat_01/workspaces/a.csv").versionId("v1").build());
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
}
