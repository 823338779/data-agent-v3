package com.dataagent.app.api;

import com.dataagent.sandbox.SandboxCredentialIssuer;
import com.dataagent.sandbox.SandboxFileStore;
import com.dataagent.sandbox.SandboxS3Stub;
import com.dataagent.model.account.AccountPrincipal;
import com.dataagent.model.sandbox.SandboxStorageProperties;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.ByteArrayOutputStream;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class SandboxFileControllerTest {
    @Test
    void specialAndNestedNamesRoundTripThroughFirewallSafePaths() throws Exception {
        SandboxS3Stub backend = new SandboxS3Stub();
        SandboxStorageProperties storage = new SandboxStorageProperties();
        SandboxFileStore store = new SandboxFileStore(backend.client(), storage);
        SandboxFileController controller = new SandboxFileController(store, storage, Clock.fixed(backend.modified, ZoneOffset.UTC));
        AccountPrincipal owner = new AccountPrincipal(UUID.randomUUID(), "owner", "");
        String sessionId = "chat_01";
        String prefix = SandboxCredentialIssuer.workspacePrefix(owner.userId(), sessionId);
        for (String relativePath : List.of("价格 +%;.txt", "~abc", "a%2Fb", "ok.txt", "charts/销售 报表.png")) {
            backend.objects.clear();
            backend.objects.put(prefix + relativePath, new byte[]{42});
            String url = store.listChangedWorkspaceFiles(owner.userId(), sessionId, Map.of()).get(0).downloadUrl();
            String segment = url.substring(url.lastIndexOf('/') + 1);
            assertTrue(segment.matches("[a-zA-Z0-9._~-]+"), url);
            ResponseEntity<StreamingResponseBody> response = controller.download(owner, sessionId, segment);
            String expectedFilename = relativePath.substring(relativePath.lastIndexOf('/') + 1);
            assertEquals(expectedFilename, response.getHeaders().getContentDisposition().getFilename());
            response.getBody().writeTo(new ByteArrayOutputStream());
        }
    }

    @Test
    void downloadsOnlyOwnedFreshWorkspaceFiles() throws Exception {
        SandboxS3Stub backend = new SandboxS3Stub();
        SandboxStorageProperties storage = new SandboxStorageProperties();
        SandboxFileStore store = new SandboxFileStore(backend.client(), storage);
        SandboxFileController controller = new SandboxFileController(store, storage, Clock.fixed(backend.modified, ZoneOffset.UTC));
        AccountPrincipal owner = new AccountPrincipal(UUID.randomUUID(), "owner", "");
        AccountPrincipal other = new AccountPrincipal(UUID.randomUUID(), "other", "");
        String sessionId = "chat_01";
        String name = "中 +%.txt";
        byte[] bytes = {42, 13, 0};
        String prefix = SandboxCredentialIssuer.workspacePrefix(owner.userId(), sessionId);
        backend.objects.put(prefix + name, bytes);
        assertEquals(404, controller.download(other, sessionId, name).getStatusCode().value());
        assertEquals(404, controller.download(owner, "other_session", name).getStatusCode().value());
        assertEquals(404, controller.download(owner, "../bad", name).getStatusCode().value());
        assertEquals(404, controller.download(owner, sessionId, "missing").getStatusCode().value());
        for (String invalid : List.of(".", "..", "../x", "/abs", "dir/", "a//b", "a/./b", "a/../b", "a\\b", "a\nb", "~a", "~Li4veA")) {
            backend.objects.put(prefix + invalid, bytes);
            assertEquals(404, controller.download(owner, sessionId, invalid).getStatusCode().value());
        }
        ResponseEntity<StreamingResponseBody> response = controller.download(owner, sessionId, name);
        assertEquals(200, response.getStatusCode().value());
        assertEquals("nosniff", response.getHeaders().getFirst("X-Content-Type-Options"));
        assertEquals(name, response.getHeaders().getContentDisposition().getFilename());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        response.getBody().writeTo(out);
        assertArrayEquals(bytes, out.toByteArray());
        backend.modified = backend.modified.minusSeconds(7 * 86400);
        assertEquals(410, controller.download(owner, sessionId, name).getStatusCode().value());
        assertTrue(backend.closed);
    }
}
