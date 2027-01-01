package com.dataagent.app.sandbox;

import com.dataagent.model.sandbox.SandboxFile;
import com.dataagent.model.sandbox.SandboxStorageProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.Delete;
import software.amazon.awssdk.services.s3.model.DeleteMarkerEntry;
import software.amazon.awssdk.services.s3.model.DeleteObjectsRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectVersionsRequest;
import software.amazon.awssdk.services.s3.model.ListObjectVersionsResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ObjectIdentifier;
import software.amazon.awssdk.services.s3.model.ObjectVersion;
import software.amazon.awssdk.services.s3.model.S3Object;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

@Component
@ConditionalOnProperty(prefix = "app.sandbox", name = "enabled", havingValue = "true")
@RequiredArgsConstructor
public class SandboxFileStore {
    private final S3Client client;
    private final SandboxStorageProperties storage;

    public String prefix(UUID userId, UUID runId) {
        return "sandbox/" + userId + "/" + runId + "/";
    }

    private List<S3Object> objects(String prefix) {
        return client.listObjectsV2(ListObjectsV2Request.builder()
                .bucket(storage.getBucket()).prefix(prefix).build()).contents();
    }

    public List<SandboxFile> list(UUID userId, UUID runId) {
        String prefix = prefix(userId, runId);
        return objects(prefix).stream().sorted(Comparator.comparing(S3Object::key)).map(object -> {
            String name = object.key().substring(prefix.length());
            String segment = name.matches("[a-zA-Z0-9._-]+") ? name
                    : "~" + Base64.getUrlEncoder().withoutPadding().encodeToString(name.getBytes(StandardCharsets.UTF_8));
            String url = "/api/sandbox/runs/" + runId + "/files/" + segment;
            return new SandboxFile(name, object.size(), url);
        }).toList();
    }

    public void deleteRun(UUID userId, UUID runId) {
        List<ObjectIdentifier> keys = objects(prefix(userId, runId)).stream()
                .map(item -> ObjectIdentifier.builder().key(item.key()).build()).toList();
        if (keys.isEmpty()) return;
        if (client.deleteObjects(DeleteObjectsRequest.builder().bucket(storage.getBucket())
                .delete(Delete.builder().objects(keys).build()).build()).hasErrors()) {
            throw new IllegalStateException("沙箱文件清理失败");
        }
    }

    public void deleteWorkspace(UUID userId, String sessionId) {
        String prefix = SandboxCredentialIssuer.workspacePrefix(userId, sessionId);
        String keyMarker = null;
        String versionIdMarker = null;
        while (true) {
            ListObjectVersionsRequest.Builder request = ListObjectVersionsRequest.builder()
                    .bucket(storage.getBucket())
                    .prefix(prefix);
            if (keyMarker != null) {
                request.keyMarker(keyMarker);
            }
            if (versionIdMarker != null) {
                request.versionIdMarker(versionIdMarker);
            }
            ListObjectVersionsResponse page = client.listObjectVersions(request.build());
            List<ObjectIdentifier> batch = new ArrayList<>();
            for (ObjectVersion version : page.versions()) {
                batch.add(ObjectIdentifier.builder().key(version.key()).versionId(version.versionId()).build());
            }
            for (DeleteMarkerEntry marker : page.deleteMarkers()) {
                batch.add(ObjectIdentifier.builder().key(marker.key()).versionId(marker.versionId()).build());
            }
            for (int start = 0; start < batch.size(); start += 1000) {
                List<ObjectIdentifier> slice = batch.subList(start, Math.min(batch.size(), start + 1000));
                if (client.deleteObjects(DeleteObjectsRequest.builder()
                        .bucket(storage.getBucket())
                        .delete(Delete.builder().objects(slice).build())
                        .build()).hasErrors()) {
                    throw new IllegalStateException("会话工作区清理失败");
                }
            }
            if (!Boolean.TRUE.equals(page.isTruncated())) {
                break;
            }
            String nextKey = page.nextKeyMarker();
            String nextVersion = page.nextVersionIdMarker();
            if (nextKey == null || (nextKey.equals(keyMarker) && java.util.Objects.equals(nextVersion, versionIdMarker))) {
                throw new IllegalStateException("会话工作区分页标记未推进，中止清理");
            }
            keyMarker = nextKey;
            versionIdMarker = nextVersion;
        }
    }

    public ResponseInputStream<GetObjectResponse> open(UUID userId, UUID runId, String fileName) {
        return client.getObject(GetObjectRequest.builder().bucket(storage.getBucket())
                .key(prefix(userId, runId) + fileName).build());
    }
}
