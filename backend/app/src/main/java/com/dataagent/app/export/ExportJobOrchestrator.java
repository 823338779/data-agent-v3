package com.dataagent.app.export;

import com.dataagent.model.export.ExportDataRequest;
import com.dataagent.model.export.ExportDataResult;
import com.dataagent.model.sandbox.SandboxJobStatus;
import com.dataagent.model.sandbox.SandboxJobState;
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
import com.dataagent.tool.metric.DeployedQueryClient;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/** 多副本无状态异步导出编排器：通过 PostgreSQL 租约推进取数、K8s 沙箱排版与产物完整性校验。 */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "app.export", name = "enabled", havingValue = "true")
public class ExportJobOrchestrator {

    private static final Logger LOG = LoggerFactory.getLogger(ExportJobOrchestrator.class);
    private static final Duration LEASE_DURATION = Duration.ofMinutes(35);
    private static final Duration RUNNING_POLL_DELAY = Duration.ofSeconds(3);
    private static final Pattern SAFE_ARTIFACT_NAME = Pattern.compile("^[\\p{L}\\p{N}][\\p{L}\\p{N}._ ()（）+,\\-]{0,194}\\.(xlsx|zip)$");

    private final ExportJobPersistenceService persistenceService;
    private final ExportObjectStore objectStore;
    private final DataExporter dataExporter;
    private final SandboxJobRunner sandboxJobRunner;
    private final AccountService accountService;
    private final ExportStorageProperties storageProperties;
    private final Clock clock;
    private final String instanceId = "agent-" + UUID.randomUUID().toString().substring(0, 8);

    @Scheduled(fixedDelayString = "${app.export.poll-delay-ms:2000}")
    public void pollAndAdvance() {
        Optional<ExportJobEntity> claimed = persistenceService.claimNextActive(instanceId, LEASE_DURATION);
        claimed.ifPresent(this::advanceJob);
    }

    void advanceJob(ExportJobEntity job) {
        ExportJobStatus status = ExportJobStatus.valueOf(job.getStatus());
        try {
            if (status == ExportJobStatus.PENDING || status == ExportJobStatus.EXPORTING_DATA) {
                runDataExportAndSubmitSandbox(job);
            } else if (status == ExportJobStatus.FORMATTING) {
                checkSandboxCompletion(job);
            }
        } catch (Exception failure) {
            LOG.error("导出任务 {} 执行失败", job.getId(), failure);
            String message = failure.getMessage() != null && !failure.getMessage().isBlank()
                    ? failure.getMessage()
                    : failure.getClass().getSimpleName();
            failAndCleanup(job.getId(), message);
        }
    }

    private void runDataExportAndSubmitSandbox(ExportJobEntity job) throws Exception {
        String rawPrefix = "raw/" + job.getId() + "/";
        persistenceService.markExportingData(job.getId(), rawPrefix);

        String platformToken = accountService.platformToken(job.getUserId());
        ExportDataResult exportResult = dataExporter.exportToStorage(new ExportDataRequest(
                job.getId(),
                job.getBuildId(),
                ExportSourceType.valueOf(job.getSourceType()),
                ExportFetchMode.valueOf(job.getFetchMode()),
                job.getQueryPayloadJson(),
                rawPrefix,
                platformToken));

        String scriptKey = "scripts/" + job.getId() + "/format.py";
        objectStore.putBytes(scriptKey, job.getFormatScript().getBytes(StandardCharsets.UTF_8), "text/x-python; charset=utf-8");

        String outputPrefix = "output/" + job.getId() + "/";
        String k8sJobName = sandboxJobRunner.submitFormatJob(job.getId(), rawPrefix, scriptKey, outputPrefix);
        persistenceService.markFormatting(job.getId(), exportResult.exportedRowCount(), scriptKey, k8sJobName);
    }

    private void checkSandboxCompletion(ExportJobEntity job) throws Exception {
        SandboxJobState state = sandboxJobRunner.inspectJob(job.getK8sJobName());
        if (state.status() == SandboxJobStatus.RUNNING) {
            persistenceService.releaseLeaseForNextPoll(job.getId(), RUNNING_POLL_DELAY);
            return;
        }
        if (state.status() == SandboxJobStatus.FAILED) {
            failAndCleanup(job.getId(), state.failureLog());
            return;
        }
        String outputPrefix = "output/" + job.getId() + "/";
        byte[] manifestBytes = objectStore.getBytes(outputPrefix + "manifest.json");
        JsonNode manifest = DeployedQueryClient.JSON_MAPPER.readTree(manifestBytes);

        String artifactFileName = manifest.path("artifactFileName").asString();
        if (!SAFE_ARTIFACT_NAME.matcher(artifactFileName).matches() || artifactFileName.contains("..")) {
            failAndCleanup(job.getId(), "沙箱产出的文件名不合法（须为 .xlsx 或 .zip）：" + artifactFileName);
            return;
        }
        String artifactObjectKey = outputPrefix + artifactFileName;
        if (!objectStore.objectExists(artifactObjectKey)) {
            failAndCleanup(job.getId(), "沙箱声明的产物文件在对象存储中不存在：" + artifactFileName);
            return;
        }
        long manifestRowCount = manifest.path("rowCount").asLong(-1L);
        Long exportedRowCount = job.getExportedRowCount();
        if (exportedRowCount == null || exportedRowCount < 0L || manifestRowCount < 0L || manifestRowCount != exportedRowCount) {
            failAndCleanup(job.getId(),
                    "沙箱输出行数校验失败：查询导出 " + exportedRowCount + " 行，产物记录 " + manifestRowCount + " 行。");
            return;
        }
        long fileSizeBytes = manifest.path("fileSizeBytes").asLong(0L);
        int partCount = manifest.path("partCount").asInt(1);
        Instant expiresAt = clock.instant().plus(Duration.ofDays(storageProperties.getRetentionDays()));
        persistenceService.markSucceeded(
                job.getId(),
                artifactFileName,
                artifactObjectKey,
                manifestRowCount,
                fileSizeBytes,
                partCount,
                expiresAt);
    }

    private void failAndCleanup(UUID jobId, String errorMessage) {
        try {
            objectStore.deletePrefix("raw/" + jobId + "/");
            objectStore.deletePrefix("scripts/" + jobId + "/");
            objectStore.deletePrefix("output/" + jobId + "/");
        } catch (RuntimeException cleanupError) {
            LOG.warn("清理失败任务 {} 的对象存储前缀失败", jobId, cleanupError);
        }
        persistenceService.markFailed(jobId, errorMessage);
    }
}
