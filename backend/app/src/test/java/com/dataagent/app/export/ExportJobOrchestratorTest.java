package com.dataagent.app.export;

import com.dataagent.app.account.AccountService;
import com.dataagent.model.config.ExportStorageProperties;
import com.dataagent.sandbox.SandboxJobRunner;
import com.dataagent.model.export.ExportFetchMode;
import com.dataagent.model.export.ExportJobStatus;
import com.dataagent.model.export.ExportSourceType;
import com.dataagent.persistence.entity.ExportJobEntity;
import com.dataagent.persistence.service.ExportJobPersistenceService;
import com.dataagent.tool.export.DataExporter;
import com.dataagent.tool.export.ExportObjectStore;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExportJobOrchestratorTest {

    @Test
    void happyPathAdvancesPendingToSucceeded() {
        Instant now = Instant.parse("2026-12-11T05:00:00Z");
        FakePersistence persistence = new FakePersistence();
        ExportJobEntity job = persistence.seedPending(5000L);
        InMemoryObjectStore store = new InMemoryObjectStore();
        DataExporter exporter = request -> new DataExporter.ExportDataResult(
                5000L, List.of(request.rawPrefix() + "part-0001.csv"), request.rawPrefix() + "schema.json");
        SandboxJobRunner runner = new SandboxJobRunner() {
            @Override
            public String submitFormatJob(UUID jobId, String rawPrefix, String scriptObjectKey, String outputPrefix) {
                store.putBytes(outputPrefix + "sales.xlsx", new byte[]{1, 2, 3}, "application/octet-stream");
                store.putBytes(outputPrefix + "manifest.json",
                        ("{\"artifactFileName\":\"sales.xlsx\",\"isZip\":false,\"partCount\":1,\"rowCount\":5000,\"fileSizeBytes\":98765}")
                                .getBytes(StandardCharsets.UTF_8),
                        "application/json");
                return "excel-export-1";
            }

            @Override
            public SandboxJobState inspectJob(String k8sJobName) {
                return new SandboxJobState(Status.SUCCEEDED, null);
            }
        };

        ExportStorageProperties properties = new ExportStorageProperties();
        properties.setRetentionDays(3);
        ExportJobOrchestrator orchestrator = new ExportJobOrchestrator(
                persistence, store, exporter, runner, stubAccountService(),
                properties, Clock.fixed(now, ZoneOffset.UTC));

        orchestrator.advanceJob(job);
        assertEquals(ExportJobStatus.FORMATTING.name(), job.getStatus());

        orchestrator.advanceJob(job);
        assertEquals(ExportJobStatus.SUCCEEDED.name(), job.getStatus());
        assertEquals("output/" + job.getId() + "/sales.xlsx", job.getOutputObjectKey());
        assertEquals(5000L, job.getRowCount());
        assertEquals(98765L, job.getFileSizeBytes());
        assertEquals(now.plus(Duration.ofDays(3)), job.getExpiresAt());
    }

    @Test
    void rejectsPathTraversalInManifestArtifactFileName() {
        FakePersistence persistence = new FakePersistence();
        ExportJobEntity job = persistence.seedFormatting(5000L);
        InMemoryObjectStore store = new InMemoryObjectStore();
        store.putBytes("output/" + job.getId() + "/manifest.json",
                "{\"artifactFileName\":\"../../other/secret.xlsx\",\"isZip\":false,\"partCount\":1,\"rowCount\":5000,\"fileSizeBytes\":100}"
                        .getBytes(StandardCharsets.UTF_8),
                "application/json");
        SandboxJobRunner runner = stubSucceededRunner();

        ExportJobOrchestrator orchestrator = new ExportJobOrchestrator(
                persistence, store, req -> null, runner, stubAccountService(),
                new ExportStorageProperties(), Clock.systemUTC());

        orchestrator.advanceJob(job);
        assertEquals(ExportJobStatus.FAILED.name(), job.getStatus());
        assertNotNull(job.getErrorMessage());
    }

    @Test
    void rejectsRowCountMismatchBetweenExportedAndManifest() {
        FakePersistence persistence = new FakePersistence();
        ExportJobEntity job = persistence.seedFormatting(5000L);
        InMemoryObjectStore store = new InMemoryObjectStore();
        store.putBytes("output/" + job.getId() + "/sales.xlsx", new byte[]{1, 2, 3}, "application/octet-stream");
        store.putBytes("output/" + job.getId() + "/manifest.json",
                "{\"artifactFileName\":\"sales.xlsx\",\"isZip\":false,\"partCount\":1,\"rowCount\":4999,\"fileSizeBytes\":100}"
                        .getBytes(StandardCharsets.UTF_8),
                "application/json");
        SandboxJobRunner runner = stubSucceededRunner();

        ExportJobOrchestrator orchestrator = new ExportJobOrchestrator(
                persistence, store, req -> null, runner, stubAccountService(),
                new ExportStorageProperties(), Clock.systemUTC());

        orchestrator.advanceJob(job);
        assertEquals(ExportJobStatus.FAILED.name(), job.getStatus());
        assertTrue(job.getErrorMessage().contains("行数"));
    }

    @Test
    void rejectsNonExcelArtifactAndMissingS3ArtifactAndCleansUpOnFailure() {
        FakePersistence persistence = new FakePersistence();
        ExportJobEntity job = persistence.seedFormatting(10L);
        InMemoryObjectStore store = new InMemoryObjectStore();
        store.putBytes("raw/" + job.getId() + "/part-0001.csv", new byte[]{1}, "text/csv");
        store.putBytes("output/" + job.getId() + "/manifest.json",
                "{\"artifactFileName\":\"manifest.json\",\"isZip\":false,\"partCount\":1,\"rowCount\":10,\"fileSizeBytes\":100}"
                        .getBytes(StandardCharsets.UTF_8),
                "application/json");

        ExportJobOrchestrator orchestrator = new ExportJobOrchestrator(
                persistence, store, req -> null, stubSucceededRunner(), stubAccountService(),
                new ExportStorageProperties(), Clock.systemUTC());
        orchestrator.advanceJob(job);
        assertEquals(ExportJobStatus.FAILED.name(), job.getStatus());
        assertTrue(store.objects.isEmpty(), "Failed job must clean up S3 prefixes");

        ExportJobEntity missingArtifactJob = persistence.seedFormatting(10L);
        store.putBytes("output/" + missingArtifactJob.getId() + "/manifest.json",
                "{\"artifactFileName\":\"sales.xlsx\",\"isZip\":false,\"partCount\":1,\"rowCount\":10,\"fileSizeBytes\":100}"
                        .getBytes(StandardCharsets.UTF_8),
                "application/json");
        orchestrator.advanceJob(missingArtifactJob);
        assertEquals(ExportJobStatus.FAILED.name(), missingArtifactJob.getStatus());
    }

    @Test
    void expirationCleanerDeletesS3PrefixesAndMarksExpired() {
        Instant now = Instant.parse("2026-12-20T05:00:00Z");
        FakePersistence persistence = new FakePersistence();
        ExportJobEntity job = persistence.seedSucceededExpired(now.minusSeconds(60));
        InMemoryObjectStore store = new InMemoryObjectStore();
        store.putBytes("raw/" + job.getId() + "/part-0001.csv", new byte[]{1}, "text/csv");
        store.putBytes("scripts/" + job.getId() + "/format.py", new byte[]{2}, "text/plain");
        store.putBytes("output/" + job.getId() + "/sales.xlsx", new byte[]{3}, "application/octet-stream");

        ExportExpirationCleaner cleaner = new ExportExpirationCleaner(
                persistence, store, Clock.fixed(now, ZoneOffset.UTC));
        cleaner.cleanExpiredExports();

        assertEquals(ExportJobStatus.EXPIRED.name(), job.getStatus());
        assertTrue(store.objects.isEmpty());
    }

    private static AccountService stubAccountService() {
        return new AccountService(null, null, null, null, null, null, null, null) {
            @Override
            public String platformToken(UUID userId) {
                return "token";
            }
        };
    }

    private static SandboxJobRunner stubSucceededRunner() {
        return new SandboxJobRunner() {
            @Override
            public String submitFormatJob(UUID jobId, String rawPrefix, String scriptObjectKey, String outputPrefix) {
                return "excel-export-1";
            }

            @Override
            public SandboxJobState inspectJob(String k8sJobName) {
                return new SandboxJobState(Status.SUCCEEDED, null);
            }
        };
    }

    private static final class FakePersistence extends ExportJobPersistenceService {
        private final List<ExportJobEntity> jobs = new ArrayList<>();

        FakePersistence() {
            super(null);
        }

        ExportJobEntity seedPending(long ignored) {
            ExportJobEntity entity = new ExportJobEntity();
            entity.setId(UUID.randomUUID());
            entity.setUserId(UUID.randomUUID());
            entity.setSessionId("session-1");
            entity.setStatus(ExportJobStatus.PENDING.name());
            entity.setSourceType(ExportSourceType.SQL.name());
            entity.setEnvironmentId(UUID.randomUUID());
            entity.setBuildId(UUID.randomUUID());
            entity.setFetchMode(ExportFetchMode.SINGLE.name());
            entity.setQueryPayloadJson("{\"sql\":\"SELECT 1\"}");
            entity.setFileName("sales.xlsx");
            entity.setFormatScript("pipeline.run()");
            jobs.add(entity);
            return entity;
        }

        ExportJobEntity seedFormatting(long exportedRows) {
            ExportJobEntity entity = seedPending(exportedRows);
            entity.setStatus(ExportJobStatus.FORMATTING.name());
            entity.setExportedRowCount(exportedRows);
            entity.setK8sJobName("excel-export-1");
            return entity;
        }

        ExportJobEntity seedSucceededExpired(Instant expiresAt) {
            ExportJobEntity entity = seedPending(10L);
            entity.setStatus(ExportJobStatus.SUCCEEDED.name());
            entity.setExpiresAt(expiresAt);
            return entity;
        }

        @Override
        public void markExportingData(UUID jobId, String rawPrefix) {
            find(jobId).setStatus(ExportJobStatus.EXPORTING_DATA.name());
            find(jobId).setRawPrefix(rawPrefix);
        }

        @Override
        public void markFormatting(UUID jobId, long exportedRowCount, String formatScriptKey, String k8sJobName) {
            ExportJobEntity entity = find(jobId);
            entity.setStatus(ExportJobStatus.FORMATTING.name());
            entity.setExportedRowCount(exportedRowCount);
            entity.setFormatScriptKey(formatScriptKey);
            entity.setK8sJobName(k8sJobName);
        }

        @Override
        public void markSucceeded(UUID jobId, String fileName, String outputObjectKey, long rowCount, long fileSizeBytes,
                int partCount, Instant expiresAt) {
            ExportJobEntity entity = find(jobId);
            entity.setStatus(ExportJobStatus.SUCCEEDED.name());
            entity.setFileName(fileName);
            entity.setOutputObjectKey(outputObjectKey);
            entity.setRowCount(rowCount);
            entity.setFileSizeBytes(fileSizeBytes);
            entity.setPartCount(partCount);
            entity.setExpiresAt(expiresAt);
        }

        @Override
        public void markFailed(UUID jobId, String errorMessage) {
            ExportJobEntity entity = find(jobId);
            entity.setStatus(ExportJobStatus.FAILED.name());
            entity.setErrorMessage(errorMessage);
        }

        @Override
        public List<ExportJobEntity> findExpiredSucceeded(Instant now, int batchLimit) {
            return jobs.stream()
                    .filter(j -> ExportJobStatus.SUCCEEDED.name().equals(j.getStatus()))
                    .filter(j -> j.getExpiresAt() != null && !j.getExpiresAt().isAfter(now))
                    .limit(batchLimit)
                    .toList();
        }

        @Override
        public void markExpired(UUID jobId) {
            find(jobId).setStatus(ExportJobStatus.EXPIRED.name());
        }

        private ExportJobEntity find(UUID jobId) {
            return jobs.stream().filter(j -> j.getId().equals(jobId)).findFirst().orElseThrow();
        }
    }

    private static final class InMemoryObjectStore implements ExportObjectStore {
        final Map<String, byte[]> objects = new LinkedHashMap<>();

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
        public boolean objectExists(String objectKey) {
            return objects.containsKey(objectKey);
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
