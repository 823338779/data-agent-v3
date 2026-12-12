package com.dataagent.app.api;

import com.dataagent.app.sandbox.SandboxFileStore;
import com.dataagent.app.sandbox.SandboxS3Stub;
import com.dataagent.model.account.AccountPrincipal;
import com.dataagent.model.sandbox.SandboxStorageProperties;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.ByteArrayOutputStream;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class SandboxFileControllerTest {
    @Test
    void specialNamesRoundTripThroughFirewallSafePaths() throws Exception {
        SandboxS3Stub backend = new SandboxS3Stub();
        SandboxStorageProperties storage = new SandboxStorageProperties();
        SandboxFileStore store = new SandboxFileStore(backend.client(), storage);
        SandboxFileController controller = new SandboxFileController(store, storage, Clock.fixed(backend.modified, ZoneOffset.UTC));
        AccountPrincipal owner = new AccountPrincipal(UUID.randomUUID(), "owner", "");
        for (String name : List.of("价格 +%;.txt", "~abc", "a%2Fb", "ok.txt")) {
            UUID run = UUID.randomUUID();
            backend.objects.put(store.prefix(owner.userId(), run) + name, new byte[]{42});
            String url = store.list(owner.userId(), run).get(0).downloadUrl();
            String segment = url.substring(url.lastIndexOf('/') + 1);
            assertTrue(segment.matches("[a-zA-Z0-9._~-]+"), url);
            ResponseEntity<StreamingResponseBody> response = controller.download(owner, run, segment);
            assertEquals(name, response.getHeaders().getContentDisposition().getFilename());
            response.getBody().writeTo(new ByteArrayOutputStream());
        }
    }

    @Test
    void downloadsOnlyOwnedFreshFiles() throws Exception {
        SandboxS3Stub backend = new SandboxS3Stub();
        SandboxStorageProperties storage = new SandboxStorageProperties();
        SandboxFileStore store = new SandboxFileStore(backend.client(), storage);
        SandboxFileController controller = new SandboxFileController(store, storage, Clock.fixed(backend.modified, ZoneOffset.UTC));
        AccountPrincipal owner = new AccountPrincipal(UUID.randomUUID(), "owner", "");
        AccountPrincipal other = new AccountPrincipal(UUID.randomUUID(), "other", "");
        UUID run = UUID.randomUUID();
        String name = "中 +%.txt";
        byte[] bytes = {42, 13, 0};
        String prefix = store.prefix(owner.userId(), run);
        backend.objects.put(prefix + name, bytes);
        assertEquals(404, controller.download(other, run, name).getStatusCode().value());
        assertEquals(404, controller.download(owner, run, "missing").getStatusCode().value());
        for (String invalid : List.of(".", "..", "../x", "a/b", "a\\b", "a\nb", "~a", "~Li4veA")) {
            backend.objects.put(prefix + invalid, bytes);
            assertEquals(404, controller.download(owner, run, invalid).getStatusCode().value());
        }
        ResponseEntity<StreamingResponseBody> response = controller.download(owner, run, name);
        assertEquals(200, response.getStatusCode().value());
        assertEquals("nosniff", response.getHeaders().getFirst("X-Content-Type-Options"));
        assertEquals(name, response.getHeaders().getContentDisposition().getFilename());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        response.getBody().writeTo(out);
        assertArrayEquals(bytes, out.toByteArray());
        backend.modified = backend.modified.minusSeconds(7 * 86400);
        assertEquals(410, controller.download(owner, run, name).getStatusCode().value());
        assertTrue(backend.closed);
    }
}
