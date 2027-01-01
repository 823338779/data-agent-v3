package com.dataagent.app.sandbox;

import com.dataagent.model.account.AccountException;
import com.dataagent.model.sandbox.SandboxStorageProperties;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.s3.model.ObjectVersion;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class SandboxWorkspaceCleanerTest {
    private final SandboxS3Stub s3 = new SandboxS3Stub();
    private final SandboxWorkspaceCleaner cleaner = new SandboxWorkspaceCleaner(
            new SandboxFileStore(s3.client(), new SandboxStorageProperties()));

    @Test
    void deletesWorkspaceSuccessfully() {
        UUID user = UUID.randomUUID();
        s3.versions.add(ObjectVersion.builder().key(user + "/chat_01/workspaces/a.csv").versionId("v1").build());

        cleaner.cleanBeforeSessionDelete(user, "chat_01");

        assertTrue(s3.versions.isEmpty());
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
}
