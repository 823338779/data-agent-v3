package com.dataagent.app.api;

import com.dataagent.model.account.AccountPrincipal;
import com.dataagent.model.config.ExportStorageProperties;
import com.dataagent.model.export.ExportJobStatus;
import com.dataagent.model.export.ExportJobView;
import com.dataagent.persistence.entity.ExportJobEntity;
import com.dataagent.persistence.service.ExportJobPersistenceService;
import com.dataagent.tool.export.ExportObjectStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** Excel 异步导出任务的状态轮询与鉴权流式下载接口。 */
@RestController
@RequestMapping("/api/exports")
@ConditionalOnProperty(prefix = "app.export", name = "enabled", havingValue = "true")
public class ExportController {

    private final ExportJobPersistenceService persistenceService;
    private final ExportObjectStore objectStore;
    private final ExportStorageProperties storageProperties;
    private final Clock clock;

    @Autowired
    public ExportController(ExportJobPersistenceService persistenceService, ExportObjectStore objectStore,
            ExportStorageProperties storageProperties) {
        this(persistenceService, objectStore, storageProperties, Clock.systemUTC());
    }

    ExportController(ExportJobPersistenceService persistenceService, ExportObjectStore objectStore,
            ExportStorageProperties storageProperties, Clock clock) {
        this.persistenceService = persistenceService;
        this.objectStore = objectStore;
        this.storageProperties = storageProperties;
        this.clock = clock;
    }

    @GetMapping("/{jobId}")
    public ResponseEntity<ExportJobView> status(@AuthenticationPrincipal AccountPrincipal account,
            @PathVariable UUID jobId) {
        Optional<ExportJobEntity> found = persistenceService.findOwned(jobId, account.userId());
        if (found.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        ExportJobEntity entity = found.get();
        ExportJobStatus status = ExportJobStatus.valueOf(entity.getStatus());
        boolean expired = isExpired(entity, status);
        ExportJobStatus effectiveStatus = expired ? ExportJobStatus.EXPIRED : status;
        boolean downloadable = effectiveStatus == ExportJobStatus.SUCCEEDED;
        ExportJobView view = new ExportJobView(
                entity.getId(),
                effectiveStatus,
                entity.getFileName(),
                entity.getExportedRowCount(),
                entity.getRowCount(),
                entity.getFileSizeBytes(),
                entity.getPartCount(),
                entity.getErrorMessage(),
                entity.getCreatedAt(),
                entity.getExpiresAt(),
                downloadable);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(view);
    }

    @GetMapping("/{jobId}/download")
    public ResponseEntity<StreamingResponseBody> download(@AuthenticationPrincipal AccountPrincipal account,
            @PathVariable UUID jobId) {
        Optional<ExportJobEntity> found = persistenceService.findOwned(jobId, account.userId());
        if (found.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        ExportJobEntity entity = found.get();
        ExportJobStatus status = ExportJobStatus.valueOf(entity.getStatus());
        if (isExpired(entity, status)) {
            return ResponseEntity.status(HttpStatus.GONE).build();
        }
        if (status != ExportJobStatus.SUCCEEDED) {
            return ResponseEntity.status(HttpStatus.CONFLICT).build();
        }

        Optional<URI> presigned = objectStore.presignDownload(
                entity.getOutputObjectKey(),
                entity.getFileName(),
                Duration.ofSeconds(storageProperties.getPresignedTtlSeconds()));
        if (presigned.isPresent()) {
            return ResponseEntity.status(HttpStatus.FOUND).location(presigned.get()).build();
        }

        String contentDisposition = ContentDisposition.attachment()
                .filename(entity.getFileName(), StandardCharsets.UTF_8)
                .build()
                .toString();
        MediaType mediaType = entity.getFileName().toLowerCase().endsWith(".zip")
                ? MediaType.parseMediaType("application/zip")
                : MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        StreamingResponseBody body = outputStream -> {
            try (InputStream source = objectStore.getStream(entity.getOutputObjectKey())) {
                source.transferTo(outputStream);
            }
        };
        ResponseEntity.BodyBuilder responseBuilder = ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .contentType(mediaType)
                .header(HttpHeaders.CONTENT_DISPOSITION, contentDisposition);
        if (entity.getFileSizeBytes() != null && entity.getFileSizeBytes() > 0L) {
            responseBuilder.contentLength(entity.getFileSizeBytes());
        }
        return responseBuilder.body(body);
    }

    private boolean isExpired(ExportJobEntity entity, ExportJobStatus status) {
        if (status == ExportJobStatus.EXPIRED) {
            return true;
        }
        Instant expiresAt = entity.getExpiresAt();
        return status == ExportJobStatus.SUCCEEDED && expiresAt != null && !expiresAt.isAfter(clock.instant());
    }
}
