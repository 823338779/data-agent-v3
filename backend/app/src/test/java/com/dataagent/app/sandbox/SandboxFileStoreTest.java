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
}
