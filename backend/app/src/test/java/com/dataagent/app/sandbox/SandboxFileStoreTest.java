package com.dataagent.app.sandbox;

import com.dataagent.model.sandbox.SandboxFile;
import com.dataagent.model.sandbox.SandboxStorageProperties;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class SandboxFileStoreTest {
    @Test
    void onlyListsAndDeletesOneRun() {
        SandboxS3Stub backend = new SandboxS3Stub();
        SandboxFileStore store = new SandboxFileStore(backend.client(), new SandboxStorageProperties());
        UUID user = UUID.randomUUID();
        UUID run = UUID.randomUUID();
        String prefix = "sandbox/" + user + "/" + run + "/";
        assertEquals(prefix, store.prefix(user, run));
        backend.objects.put(prefix + "中 +%.txt", new byte[]{1, 2});
        backend.objects.put(store.prefix(user, UUID.randomUUID()) + "中 +%.txt", new byte[]{3});
        backend.objects.put(store.prefix(UUID.randomUUID(), run) + "中 +%.txt", new byte[]{4});
        assertEquals(List.of(new SandboxFile("中 +%.txt", 2, "/api/sandbox/runs/" + run
                + "/files/~5LitICslLnR4dA")), store.list(user, run));
        store.deleteRun(user, run);
        assertTrue(store.list(user, run).isEmpty());
        assertEquals(2, backend.objects.size());
    }

    @Test
    void deleteWorkspaceDeletesAllVersionsAndDeleteMarkersAcrossPages() {
        SandboxS3Stub backend = new SandboxS3Stub();
        backend.listVersionsPageSize = 2;
        SandboxFileStore store = new SandboxFileStore(backend.client(), new SandboxStorageProperties());
        UUID user = UUID.randomUUID();
        String targetPrefix = user + "/chat_01/workspaces/";
        String otherSessionPrefix = user + "/chat_02/workspaces/";
        backend.versions.add(software.amazon.awssdk.services.s3.model.ObjectVersion.builder()
                .key(targetPrefix + "a.csv").versionId("v1").build());
        backend.versions.add(software.amazon.awssdk.services.s3.model.ObjectVersion.builder()
                .key(targetPrefix + "a.csv").versionId("v2").build());
        backend.versions.add(software.amazon.awssdk.services.s3.model.ObjectVersion.builder()
                .key(targetPrefix + "b.csv").versionId("v3").build());
        backend.versions.add(software.amazon.awssdk.services.s3.model.ObjectVersion.builder()
                .key(otherSessionPrefix + "keep.csv").versionId("v4").build());
        backend.deleteMarkers.add(software.amazon.awssdk.services.s3.model.DeleteMarkerEntry.builder()
                .key(targetPrefix + "old.csv").versionId("dm1").build());

        store.deleteWorkspace(user, "chat_01");

        assertEquals(1, backend.versions.size());
        assertEquals(otherSessionPrefix + "keep.csv", backend.versions.get(0).key());
        assertTrue(backend.deleteMarkers.isEmpty());
        assertFalse(backend.seenKeyMarkers.isEmpty());
    }
}
