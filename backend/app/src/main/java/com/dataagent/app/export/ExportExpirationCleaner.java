package com.dataagent.app.export;

import com.dataagent.persistence.entity.ExportJobEntity;
import com.dataagent.persistence.service.ExportJobPersistenceService;
import com.dataagent.tool.export.ExportObjectStore;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.List;

/** 定时清理已过期的导出产物（S3 原始数据、排版脚本与最终文件）并将状态置为 EXPIRED。 */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "app.export", name = "enabled", havingValue = "true")
public class ExportExpirationCleaner {

    private static final int BATCH_LIMIT = 50;

    private final ExportJobPersistenceService persistenceService;
    private final ExportObjectStore objectStore;
    private final Clock clock;

    @Scheduled(fixedDelayString = "${app.export.cleanup-delay-ms:600000}")
    public void cleanExpiredExports() {
        List<ExportJobEntity> expired = persistenceService.findExpiredSucceeded(clock.instant(), BATCH_LIMIT);
        for (ExportJobEntity job : expired) {
            objectStore.deletePrefix("raw/" + job.getId() + "/");
            objectStore.deletePrefix("scripts/" + job.getId() + "/");
            objectStore.deletePrefix("output/" + job.getId() + "/");
            persistenceService.markExpired(job.getId());
        }
    }
}
