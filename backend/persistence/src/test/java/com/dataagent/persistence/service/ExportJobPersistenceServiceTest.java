package com.dataagent.persistence.service;

import com.dataagent.model.export.ExportFetchMode;
import com.dataagent.model.export.ExportJobStatus;
import com.dataagent.model.export.ExportSourceType;
import com.dataagent.persistence.entity.ExportJobEntity;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExportJobPersistenceServiceTest {

    @Test
    void createPendingAndFindOwnedEnforcesUserOwnership() {
        InMemoryExportJobStore store = new InMemoryExportJobStore();
        Clock clock = Clock.fixed(Instant.parse("2026-12-11T05:00:00Z"), ZoneOffset.UTC);
        ExportJobPersistenceService service = new ExportJobPersistenceService(store.mapper(), clock);

        UUID userA = UUID.randomUUID();
        UUID userB = UUID.randomUUID();
        ExportJobEntity created = service.createPending(
                userA, "session-1", "call-1", ExportSourceType.SQL,
                UUID.randomUUID(), UUID.randomUUID(), ExportFetchMode.SINGLE,
                "{\"sql\":\"SELECT 1\"}", "sales.xlsx", "pipeline.run()");

        assertNotNull(created.getId());
        assertEquals(ExportJobStatus.PENDING.name(), created.getStatus());
        assertTrue(service.findOwned(created.getId(), userA).isPresent());
        assertTrue(service.findOwned(created.getId(), userB).isEmpty());
    }

    @Test
    void claimNextActiveSkipsLockedOrLeasedRowsUntilLeaseExpires() {
        InMemoryExportJobStore store = new InMemoryExportJobStore();
        MutableClock clock = new MutableClock(Instant.parse("2026-12-11T05:00:00Z"));
        ExportJobPersistenceService service = new ExportJobPersistenceService(store.mapper(), clock);

        ExportJobEntity created = service.createPending(
                UUID.randomUUID(), "session-1", "call-1", ExportSourceType.SQL,
                UUID.randomUUID(), UUID.randomUUID(), ExportFetchMode.SINGLE,
                "{\"sql\":\"SELECT 1\"}", "sales.xlsx", "pipeline.run()");

        Optional<ExportJobEntity> firstClaim = service.claimNextActive("pod-1", Duration.ofMinutes(2));
        assertTrue(firstClaim.isPresent());
        assertEquals(created.getId(), firstClaim.get().getId());
        assertEquals("pod-1", firstClaim.get().getLeaseOwner());

        Optional<ExportJobEntity> secondClaim = service.claimNextActive("pod-2", Duration.ofMinutes(2));
        assertTrue(secondClaim.isEmpty());

        clock.advance(Duration.ofMinutes(3));
        Optional<ExportJobEntity> afterExpiryClaim = service.claimNextActive("pod-2", Duration.ofMinutes(2));
        assertTrue(afterExpiryClaim.isPresent());
        assertEquals("pod-2", afterExpiryClaim.get().getLeaseOwner());
    }

    @Test
    void stateTransitionsAndExpiration() {
        InMemoryExportJobStore store = new InMemoryExportJobStore();
        Instant now = Instant.parse("2026-12-11T05:00:00Z");
        Clock clock = Clock.fixed(now, ZoneOffset.UTC);
        ExportJobPersistenceService service = new ExportJobPersistenceService(store.mapper(), clock);

        UUID userId = UUID.randomUUID();
        ExportJobEntity created = service.createPending(
                userId, "session-1", "call-1", ExportSourceType.SQL,
                UUID.randomUUID(), UUID.randomUUID(), ExportFetchMode.SINGLE,
                "{\"sql\":\"SELECT 1\"}", "sales.xlsx", "pipeline.run()");

        service.markExportingData(created.getId(), "raw/" + created.getId() + "/");
        assertEquals(ExportJobStatus.EXPORTING_DATA.name(), service.findOwned(created.getId(), userId).orElseThrow().getStatus());

        service.markFormatting(created.getId(), 5000L, "scripts/" + created.getId() + "/format.py", "excel-export-1");
        ExportJobEntity formatting = service.findOwned(created.getId(), userId).orElseThrow();
        assertEquals(ExportJobStatus.FORMATTING.name(), formatting.getStatus());
        assertEquals(5000L, formatting.getExportedRowCount());

        Instant expiresAt = now.minusSeconds(10);
        service.markSucceeded(created.getId(), "sales.zip", "output/" + created.getId() + "/sales.zip",
                5000L, 123456L, 2, expiresAt);
        ExportJobEntity succeeded = service.findOwned(created.getId(), userId).orElseThrow();
        assertEquals(ExportJobStatus.SUCCEEDED.name(), succeeded.getStatus());
        assertEquals(2, succeeded.getPartCount());

        List<ExportJobEntity> expired = service.findExpiredSucceeded(now, 10);
        assertEquals(1, expired.size());
        assertEquals(created.getId(), expired.get(0).getId());

        service.markExpired(created.getId());
        assertEquals(ExportJobStatus.EXPIRED.name(), service.findOwned(created.getId(), userId).orElseThrow().getStatus());
    }

    @Test
    void migrationV27DefinesExportJobsTableAndIndexes() throws IOException {
        try (InputStream stream = getClass().getClassLoader().getResourceAsStream("db/migration/V27__excel_export_job.sql")) {
            assertNotNull(stream, "V27__excel_export_job.sql must exist");
            String sql = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(sql.contains("CREATE TABLE export_jobs"));
            assertTrue(sql.contains("lease_until"));
            assertTrue(sql.contains("expires_at"));
        }
    }
}
