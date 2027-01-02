package com.dataagent.sandbox;

import com.dataagent.model.sandbox.SandboxFile;
import com.dataagent.model.sandbox.SandboxStorageProperties;
import com.dataagent.model.sandbox.WorkspaceFileSnapshot;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class SandboxFileStoreTest {
    @Test
    void listsOnlyAddedOrModifiedWorkspaceFilesForTargetSession() {
        SandboxS3Stub backend = new SandboxS3Stub();
        SandboxFileStore store = new SandboxFileStore(backend.client(), new SandboxStorageProperties());
        UUID user = UUID.randomUUID();
        String prefix = SandboxCredentialIssuer.workspacePrefix(user, "chat_01");
        backend.objects.put(prefix + "existing.csv", new byte[]{1, 2});
        backend.objects.put(prefix + "unchanged.txt", new byte[]{3});
        backend.objects.put(SandboxCredentialIssuer.workspacePrefix(user, "chat_02") + "other.txt", new byte[]{4});
        backend.objects.put(SandboxCredentialIssuer.workspacePrefix(UUID.randomUUID(), "chat_01") + "other.txt", new byte[]{5});

        Map<String, WorkspaceFileSnapshot> before = store.snapshotWorkspace(user, "chat_01");
        backend.objects.put(prefix + "existing.csv", new byte[]{1, 9});
        backend.objects.put(prefix + "charts/中 +%.png", new byte[]{1, 2, 3});
        backend.objects.put(prefix + "report.csv", new byte[]{7});

        List<SandboxFile> changed = store.listChangedWorkspaceFiles(user, "chat_01", before);
        assertEquals(List.of(
                new SandboxFile("charts/中 +%.png", 3,
                        "/api/sandbox/sessions/chat_01/files/" + SandboxFileStore.encodePathSegment("charts/中 +%.png")),
                new SandboxFile("existing.csv", 2, "/api/sandbox/sessions/chat_01/files/existing.csv"),
                new SandboxFile("report.csv", 1, "/api/sandbox/sessions/chat_01/files/report.csv")),
                changed);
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
