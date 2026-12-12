package com.dataagent.app.api;

import com.dataagent.app.sandbox.SandboxFileStore;
import com.dataagent.model.account.AccountPrincipal;
import com.dataagent.model.sandbox.SandboxStorageProperties;
import lombok.RequiredArgsConstructor;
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
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.UUID;

@RestController
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "app.sandbox", name = "enabled", havingValue = "true")
public class SandboxFileController {
    private final SandboxFileStore store;
    private final SandboxStorageProperties storage;
    private final Clock clock;

    @GetMapping("/api/sandbox/runs/{runId}/files/{fileName}")
    public ResponseEntity<StreamingResponseBody> download(@AuthenticationPrincipal AccountPrincipal account,
            @PathVariable UUID runId, @PathVariable String fileName) {
        if (fileName.startsWith("~")) {
            try {
                fileName = new String(Base64.getUrlDecoder().decode(fileName.substring(1)), StandardCharsets.UTF_8);
            } catch (IllegalArgumentException invalid) {
                return ResponseEntity.notFound().build();
            }
        }
        if (fileName.isEmpty() || fileName.equals(".") || fileName.equals("..") || fileName.contains("/")
                || fileName.contains("\\") || fileName.chars().anyMatch(c -> c < 32 || c == 127)) {
            return ResponseEntity.notFound().build();
        }
        ResponseInputStream<GetObjectResponse> source;
        try {
            source = store.open(account.userId(), runId, fileName);
        } catch (S3Exception failure) {
            if (failure.statusCode() == 404) return ResponseEntity.notFound().build();
            throw failure;
        }
        if (!source.response().lastModified().plus(Duration.ofDays(storage.getRetentionDays())).isAfter(clock.instant())) {
            source.abort();
            return ResponseEntity.status(HttpStatus.GONE).build();
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_OCTET_STREAM).contentLength(source.response().contentLength())
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(fileName, StandardCharsets.UTF_8).build().toString())
                .body(output -> {
                    try (source) {
                        source.transferTo(output);
                    }
                });
    }
}
