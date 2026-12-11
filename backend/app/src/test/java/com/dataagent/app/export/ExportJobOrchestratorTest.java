package com.dataagent.app.export;

import com.dataagent.model.export.ExportDataResult;
import com.dataagent.app.account.AccountService;
import com.dataagent.model.config.ExportStorageProperties;
import com.dataagent.sandbox.SandboxJobRunner;
import com.dataagent.model.export.ExportJobStatus;
import com.dataagent.persistence.entity.ExportJobEntity;
import com.dataagent.tool.export.DataExporter;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExportJobOrchestratorTest {

    @Test
    void happyPathAdvancesPendingToSucceeded() {
        Instant now = Instant.parse("2026-12-11T05:00:00Z");
        ExportJobTestPersistence persistence = new ExportJobTestPersistence();
        ExportJobEntity job = persistence.seedPending(5000L);
        OrchestratorTestObjectStore store = new OrchestratorTestObjectStore();
        DataExporter exporter = request -> new ExportDataResult(
                5000L, List.of(request.rawPrefix() + "part-0001.csv"), request.rawPrefix() + "schema.json");
        SandboxJobRunner runner = new SuccessfulExportSandboxJobRunner(store);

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
        ExportJobTestPersistence persistence = new ExportJobTestPersistence();
        ExportJobEntity job = persistence.seedFormatting(5000L);
        OrchestratorTestObjectStore store = new OrchestratorTestObjectStore();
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
        ExportJobTestPersistence persistence = new ExportJobTestPersistence();
        ExportJobEntity job = persistence.seedFormatting(5000L);
        OrchestratorTestObjectStore store = new OrchestratorTestObjectStore();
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
        ExportJobTestPersistence persistence = new ExportJobTestPersistence();
        ExportJobEntity job = persistence.seedFormatting(10L);
        OrchestratorTestObjectStore store = new OrchestratorTestObjectStore();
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
        ExportJobTestPersistence persistence = new ExportJobTestPersistence();
        ExportJobEntity job = persistence.seedSucceededExpired(now.minusSeconds(60));
        OrchestratorTestObjectStore store = new OrchestratorTestObjectStore();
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
        return new ExportTestAccountService();
    }

    private static SandboxJobRunner stubSucceededRunner() {
        return new SucceededSandboxJobRunner();
    }

}
