package com.dataagent.app.export;

import com.dataagent.model.export.ExportFetchMode;
import com.dataagent.model.export.ExportJobStatus;
import com.dataagent.model.export.ExportSourceType;
import com.dataagent.persistence.entity.ExportJobEntity;
import com.dataagent.persistence.service.ExportJobPersistenceService;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

final class ExportJobTestPersistence extends ExportJobPersistenceService {
    private final List<ExportJobEntity> jobs = new ArrayList<>();

    ExportJobTestPersistence() {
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
