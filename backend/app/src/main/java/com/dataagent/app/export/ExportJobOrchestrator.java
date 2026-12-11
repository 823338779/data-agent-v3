package com.dataagent.app.export;

import com.dataagent.model.export.ExportFetchMode;
import com.dataagent.model.export.ExportJobStatus;
import com.dataagent.model.export.ExportSourceType;
import com.dataagent.persistence.entity.ExportJobEntity;
import com.dataagent.persistence.service.ExportJobPersistenceService;
import com.dataagent.tool.export.DataExporter;
import com.dataagent.tool.export.ExportObjectStore;
import com.dataagent.tool.metric.DeployedQueryClient;
import org.springframework.scheduling.annotation.Scheduled;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;

/** 多副本无状态异步导出编排器：通过 PostgreSQL 租约推进取数、K8s 沙箱排版与产物完整性校验。 */
public class ExportJobOrchestrator {

    private static final Duration LEASE_DURATION = Duration.ofMinutes(5);
    private static final Pattern SAFE_ARTIFACT_NAME = Pattern.compile("^[\\p{L}\\p{N}._ -]{1,200}$");

    private final ExportJobPersistenceService persistenceService;
    private final ExportObjectStore objectStore;
    private final DataExporter dataExporter;
    private final SandboxJobRunner sandboxJobRunner;
    private final Function<UUID, String> platformTokenProvider;
    private final Duration retentionDuration;
    private final Clock clock;
    private final String instanceId;

    public ExportJobOrchestrator(ExportJobPersistenceService persistenceService, ExportObjectStore objectStore,
            DataExporter dataExporter, SandboxJobRunner sandboxJobRunner, Function<UUID, String> platformTokenProvider,
            Duration retentionDuration, Clock clock, String instanceId) {
        this.persistenceService = persistenceService;
        this.objectStore = objectStore;
        this.dataExporter = dataExporter;
        this.sandboxJobRunner = sandboxJobRunner;
        this.platformTokenProvider = platformTokenProvider;
        this.retentionDuration = retentionDuration;
        this.clock = clock;
        this.instanceId = instanceId;
    }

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
            persistenceService.markFailed(job.getId(), failure.getMessage());
        }
    }

    private void runDataExportAndSubmitSandbox(ExportJobEntity job) throws Exception {
        String rawPrefix = "raw/" + job.getId() + "/";
        persistenceService.markExportingData(job.getId(), rawPrefix);

        String platformToken = platformTokenProvider.apply(job.getUserId());
        DataExporter.ExportDataResult exportResult = dataExporter.exportToStorage(new DataExporter.ExportDataRequest(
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
        SandboxJobRunner.SandboxJobState state = sandboxJobRunner.inspectJob(job.getK8sJobName());
        if (state.status() == SandboxJobRunner.Status.RUNNING) {
            return;
        }
        if (state.status() == SandboxJobRunner.Status.FAILED) {
            persistenceService.markFailed(job.getId(), state.failureLog());
            return;
        }
        String outputPrefix = "output/" + job.getId() + "/";
        byte[] manifestBytes = objectStore.getBytes(outputPrefix + "manifest.json");
        JsonNode manifest = DeployedQueryClient.JSON_MAPPER.readTree(manifestBytes);

        String artifactFileName = manifest.path("artifactFileName").asString();
        if (!SAFE_ARTIFACT_NAME.matcher(artifactFileName).matches() || artifactFileName.contains("..")) {
            persistenceService.markFailed(job.getId(), "沙箱产出的文件名不合法：" + artifactFileName);
            return;
        }
        long manifestRowCount = manifest.path("rowCount").asLong(-1L);
        long expectedRowCount = job.getExportedRowCount() == null ? -1L : job.getExportedRowCount();
        if (manifestRowCount != expectedRowCount) {
            persistenceService.markFailed(job.getId(),
                    "沙箱输出行数校验失败：查询导出 " + expectedRowCount + " 行，产物记录 " + manifestRowCount + " 行。");
            return;
        }
        long fileSizeBytes = manifest.path("fileSizeBytes").asLong(0L);
        int partCount = manifest.path("partCount").asInt(1);
        Instant expiresAt = clock.instant().plus(retentionDuration);
        persistenceService.markSucceeded(
                job.getId(),
                artifactFileName,
                outputPrefix + artifactFileName,
                manifestRowCount,
                fileSizeBytes,
                partCount,
                expiresAt);
    }
}
