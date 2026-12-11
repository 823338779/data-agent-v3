package com.dataagent.persistence.service;

import com.dataagent.model.export.ExportFetchMode;
import com.dataagent.model.export.ExportJobStatus;
import com.dataagent.model.export.ExportSourceType;
import com.dataagent.persistence.entity.ExportJobEntity;
import com.dataagent.persistence.mapper.ExportJobMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Excel 异步导出任务的持久化与多副本租约抢占服务。 */
@Service("exportJobPersistenceService")
public class ExportJobPersistenceService {

    private final ExportJobMapper mapper;
    private final Clock clock;

    @Autowired
    public ExportJobPersistenceService(ExportJobMapper mapper) {
        this(mapper, Clock.systemUTC());
    }

    ExportJobPersistenceService(ExportJobMapper mapper, Clock clock) {
        this.mapper = mapper;
        this.clock = clock;
    }

    public ExportJobEntity createPending(UUID userId, String sessionId, String toolCallId, ExportSourceType sourceType,
            UUID environmentId, UUID buildId, ExportFetchMode fetchMode, String queryPayloadJson,
            String fileName, String formatScript) {
        ExportJobEntity entity = new ExportJobEntity();
        entity.setId(UUID.randomUUID());
        entity.setUserId(userId);
        entity.setSessionId(sessionId);
        entity.setToolCallId(toolCallId);
        entity.setStatus(ExportJobStatus.PENDING.name());
        entity.setSourceType(sourceType.name());
        entity.setEnvironmentId(environmentId);
        entity.setBuildId(buildId);
        entity.setFetchMode(fetchMode.name());
        entity.setQueryPayloadJson(queryPayloadJson);
        entity.setFileName(fileName);
        entity.setFormatScript(formatScript);
        mapper.insert(entity);
        return entity;
    }

    public Optional<ExportJobEntity> findOwned(UUID jobId, UUID userId) {
        return Optional.ofNullable(mapper.findOwned(jobId, userId));
    }

    @Transactional
    public Optional<ExportJobEntity> claimNextActive(String leaseOwner, Duration leaseDuration) {
        Instant now = clock.instant();
        ExportJobEntity candidate = mapper.selectNextClaimable(now);
        if (candidate == null) {
            return Optional.empty();
        }
        Instant leaseUntil = now.plus(leaseDuration);
        mapper.updateLease(candidate.getId(), leaseOwner, leaseUntil);
        candidate.setLeaseOwner(leaseOwner);
        candidate.setLeaseUntil(leaseUntil);
        return Optional.of(candidate);
    }

    public void markExportingData(UUID jobId, String rawPrefix) {
        mapper.updateExportingData(jobId, rawPrefix);
    }

    public void markFormatting(UUID jobId, long exportedRowCount, String formatScriptKey, String k8sJobName) {
        mapper.updateFormatting(jobId, exportedRowCount, formatScriptKey, k8sJobName);
    }

    public void releaseLeaseForNextPoll(UUID jobId, Duration delay) {
        mapper.updateLease(jobId, null, clock.instant().plus(delay));
    }

    public void markSucceeded(UUID jobId, String fileName, String outputObjectKey, long rowCount, long fileSizeBytes,
            int partCount, Instant expiresAt) {
        mapper.updateSucceeded(jobId, fileName, outputObjectKey, rowCount, fileSizeBytes, partCount, expiresAt);
    }

    public void markFailed(UUID jobId, String errorMessage) {
        mapper.updateFailed(jobId, errorMessage);
    }

    public List<ExportJobEntity> findExpiredSucceeded(Instant now, int batchLimit) {
        return mapper.selectExpiredSucceeded(now, batchLimit);
    }

    public void markExpired(UUID jobId) {
        mapper.updateExpired(jobId);
    }
}
