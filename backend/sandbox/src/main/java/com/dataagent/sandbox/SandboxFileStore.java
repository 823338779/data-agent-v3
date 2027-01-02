package com.dataagent.sandbox;

import com.dataagent.model.sandbox.SandboxFile;
import com.dataagent.model.sandbox.SandboxStorageProperties;
import com.dataagent.model.sandbox.WorkspaceFileSnapshot;
import lombok.RequiredArgsConstructor;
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
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.ObjectIdentifier;
import software.amazon.awssdk.services.s3.model.ObjectVersion;
import software.amazon.awssdk.services.s3.model.S3Object;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

@Component
@RequiredArgsConstructor
public class SandboxFileStore {
    private final S3Client client;
    private final SandboxStorageProperties storage;

    public Map<String, WorkspaceFileSnapshot> snapshotWorkspace(UUID userId, String sessionId) {
        String prefix = SandboxCredentialIssuer.workspacePrefix(userId, sessionId);
        Map<String, WorkspaceFileSnapshot> snapshot = new LinkedHashMap<>();
        for (S3Object object : listAllObjects(prefix)) {
            String relativePath = object.key().substring(prefix.length());
            if (relativePath.isEmpty() || relativePath.endsWith("/")) {
                continue;
            }
            snapshot.put(relativePath, new WorkspaceFileSnapshot(
                    object.size() == null ? 0L : object.size(),
                    object.eTag(),
                    object.lastModified()));
        }
        return snapshot;
    }

    public List<SandboxFile> listChangedWorkspaceFiles(
            UUID userId, String sessionId, Map<String, WorkspaceFileSnapshot> before) {
        Map<String, WorkspaceFileSnapshot> after = snapshotWorkspace(userId, sessionId);
        List<SandboxFile> changed = new ArrayList<>();
        after.entrySet().stream()
                .sorted(Map.Entry.comparingByKey(Comparator.naturalOrder()))
                .forEach(entry -> {
                    String relativePath = entry.getKey();
                    WorkspaceFileSnapshot current = entry.getValue();
                    if (!Objects.equals(before.get(relativePath), current)) {
                        String segment = encodePathSegment(relativePath);
                        String url = "/api/sandbox/sessions/" + sessionId + "/files/" + segment;
                        changed.add(new SandboxFile(relativePath, current.sizeBytes(), url));
                    }
                });
        return changed;
    }

    public ResponseInputStream<GetObjectResponse> openWorkspaceFile(UUID userId, String sessionId, String relativePath) {
        String key = SandboxCredentialIssuer.workspacePrefix(userId, sessionId) + relativePath;
        return client.getObject(GetObjectRequest.builder()
                .bucket(storage.getBucket())
                .key(key)
                .build());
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
            if (nextKey == null || (nextKey.equals(keyMarker) && Objects.equals(nextVersion, versionIdMarker))) {
                throw new IllegalStateException("会话工作区分页标记未推进，中止清理");
            }
            keyMarker = nextKey;
            versionIdMarker = nextVersion;
        }
    }

    public static String encodePathSegment(String relativePath) {
        if (relativePath.matches("[a-zA-Z0-9._-]+") && !relativePath.equals(".") && !relativePath.equals("..")) {
            return relativePath;
        }
        return "~" + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(relativePath.getBytes(StandardCharsets.UTF_8));
    }

    private List<S3Object> listAllObjects(String prefix) {
        List<S3Object> result = new ArrayList<>();
        String continuationToken = null;
        while (true) {
            ListObjectsV2Request.Builder request = ListObjectsV2Request.builder()
                    .bucket(storage.getBucket())
                    .prefix(prefix);
            if (continuationToken != null) {
                request.continuationToken(continuationToken);
            }
            ListObjectsV2Response page = client.listObjectsV2(request.build());
            result.addAll(page.contents());
            if (!Boolean.TRUE.equals(page.isTruncated())) {
                break;
            }
            continuationToken = page.nextContinuationToken();
            if (continuationToken == null) {
                break;
            }
        }
        return result;
    }
}
