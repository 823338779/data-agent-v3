package com.dataagent.app.api;

import com.dataagent.app.account.AccountPrincipal;
import com.dataagent.model.config.ExportStorageProperties;
import com.dataagent.model.export.ExportJobStatus;
import com.dataagent.model.export.ExportJobView;
import com.dataagent.persistence.entity.ExportJobEntity;
import com.dataagent.persistence.service.ExportJobPersistenceService;
import com.dataagent.tool.export.ExportObjectStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExportControllerTest {

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void exportSwitchControlsControllerBeforeStorageBeansAreProcessed(boolean enabled) {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test",
                    Map.of("app.export.enabled", Boolean.toString(enabled))));
            context.register(ExportController.class, ExportTestConfiguration.class);
            context.refresh();
            assertEquals(enabled ? 1 : 0, context.getBeansOfType(ExportController.class).size());
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class ExportTestConfiguration {
        @Bean
        ExportObjectStore objectStore() {
            return new InMemoryObjectStore();
        }

        @Bean
        ExportJobPersistenceService persistenceService() {
            return new ExportJobPersistenceService(null);
        }

        @Bean
        ExportStorageProperties storageProperties() {
            return new ExportStorageProperties();
        }
    }

    @Test
    void getStatusReturnsOwnedJobAndReturns404ForOtherUser() {
        UUID userA = UUID.randomUUID();
        UUID userB = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        Instant now = Instant.parse("2026-12-11T05:00:00Z");

        ExportJobEntity entity = buildEntity(jobId, userA, ExportJobStatus.SUCCEEDED, "2026Q4_销售明细.xlsx", now.plus(Duration.ofDays(7)));
        ExportController controller = new ExportController(
                stubPersistence(entity), new InMemoryObjectStore(), new ExportStorageProperties(), Clock.fixed(now, ZoneOffset.UTC));

        ResponseEntity<ExportJobView> ownerResponse = controller.status(new AccountPrincipal(userA, "alice", "hash"), jobId);
        assertEquals(HttpStatus.OK, ownerResponse.getStatusCode());
        assertNotNull(ownerResponse.getBody());
        assertEquals(ExportJobStatus.SUCCEEDED, ownerResponse.getBody().status());
        assertTrue(ownerResponse.getBody().downloadable());

        ResponseEntity<ExportJobView> otherResponse = controller.status(new AccountPrincipal(userB, "bob", "hash"), jobId);
        assertEquals(HttpStatus.NOT_FOUND, otherResponse.getStatusCode());
    }

    @Test
    void downloadStreamsBytesWithUtf8Rfc5987ContentDispositionForChineseFileName() throws Exception {
        UUID userId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        Instant now = Instant.parse("2026-12-11T05:00:00Z");
        ExportJobEntity entity = buildEntity(jobId, userId, ExportJobStatus.SUCCEEDED, "2026Q4_销售明细.xlsx", now.plus(Duration.ofDays(7)));
        entity.setOutputObjectKey("output/" + jobId + "/2026Q4_销售明细.xlsx");

        InMemoryObjectStore store = new InMemoryObjectStore();
        byte[] content = "PK-fake-xlsx-bytes".getBytes(StandardCharsets.UTF_8);
        store.putBytes(entity.getOutputObjectKey(), content, "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");

        ExportController controller = new ExportController(
                stubPersistence(entity), store, new ExportStorageProperties(), Clock.fixed(now, ZoneOffset.UTC));

        ResponseEntity<StreamingResponseBody> response = controller.download(new AccountPrincipal(userId, "alice", "hash"), jobId);
        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals(4096L, response.getHeaders().getContentLength());
        String disposition = response.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION);
        assertNotNull(disposition);
        assertTrue(disposition.contains("attachment"));
        assertTrue(disposition.contains("filename*=UTF-8''"));

        ByteArrayOutputStream output = new ByteArrayOutputStream();
        response.getBody().writeTo(output);
        assertArrayEquals(content, output.toByteArray());
    }

    @Test
    void downloadReturns410WhenExpiredAnd404ForOtherUser() {
        UUID userA = UUID.randomUUID();
        UUID userB = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        Instant now = Instant.parse("2026-12-11T05:00:00Z");

        ExportJobEntity expiredEntity = buildEntity(jobId, userA, ExportJobStatus.EXPIRED, "sales.xlsx", now.minusSeconds(60));
        ExportController controller = new ExportController(
                stubPersistence(expiredEntity), new InMemoryObjectStore(), new ExportStorageProperties(), Clock.fixed(now, ZoneOffset.UTC));

        assertEquals(HttpStatus.GONE, controller.download(new AccountPrincipal(userA, "alice", "hash"), jobId).getStatusCode());
        assertEquals(HttpStatus.NOT_FOUND, controller.download(new AccountPrincipal(userB, "bob", "hash"), jobId).getStatusCode());
    }

    private static ExportJobEntity buildEntity(UUID jobId, UUID userId, ExportJobStatus status, String fileName, Instant expiresAt) {
        ExportJobEntity entity = new ExportJobEntity();
        entity.setId(jobId);
        entity.setUserId(userId);
        entity.setSessionId("session-1");
        entity.setStatus(status.name());
        entity.setFileName(fileName);
        entity.setRowCount(1000L);
        entity.setFileSizeBytes(4096L);
        entity.setPartCount(1);
        entity.setExpiresAt(expiresAt);
        return entity;
    }

    private static ExportJobPersistenceService stubPersistence(ExportJobEntity entity) {
        return new ExportJobPersistenceService(null) {
            @Override
            public Optional<ExportJobEntity> findOwned(UUID jobId, UUID userId) {
                return entity.getId().equals(jobId) && entity.getUserId().equals(userId)
                        ? Optional.of(entity)
                        : Optional.empty();
            }
        };
    }

    private static final class InMemoryObjectStore implements ExportObjectStore {
        private final Map<String, byte[]> objects = new LinkedHashMap<>();

        @Override
        public void putBytes(String objectKey, byte[] content, String contentType) {
            objects.put(objectKey, content.clone());
        }

        @Override
        public void putStream(String objectKey, InputStream stream, long contentLength, String contentType) throws IOException {
            objects.put(objectKey, stream.readAllBytes());
        }

        @Override
        public InputStream getStream(String objectKey) {
            return new ByteArrayInputStream(objects.get(objectKey));
        }

        @Override
        public byte[] getBytes(String objectKey) {
            return objects.get(objectKey);
        }

        @Override
        public Optional<URI> presignDownload(String objectKey, String downloadFileName, Duration ttl) {
            return Optional.empty();
        }

        @Override
        public void deletePrefix(String prefix) {
            objects.keySet().removeIf(key -> key.startsWith(prefix));
        }
    }
}
