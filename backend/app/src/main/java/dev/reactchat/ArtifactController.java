package dev.reactchat;

import dev.reactchat.persistence.ArtifactMapper;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

@RestController
class ArtifactController {
    private final ArtifactMapper artifacts;

    ArtifactController(ArtifactMapper artifacts) {
        this.artifacts = artifacts;
    }

    @GetMapping(ChatController.SESSIONS + "/{sessionId}/artifacts/{id}")
    ResponseEntity<byte[]> download(@PathVariable UUID sessionId, @PathVariable UUID id) {
        ArtifactMapper.File file = artifacts.find(sessionId, id);
        if (file == null) return ResponseEntity.notFound().build();
        String type = file.filename().endsWith(".docx") ? "wordprocessingml.document" : "presentationml.presentation";
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument." + type))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(file.filename(), StandardCharsets.UTF_8).build().toString())
                .body(file.content());
    }
}
