package com.dataagent.app.sandbox;

import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.*;

import java.io.ByteArrayInputStream;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class SandboxS3Stub {
    public final Map<String, byte[]> objects = new HashMap<>();
    public final List<ObjectVersion> versions = new ArrayList<>();
    public final List<DeleteMarkerEntry> deleteMarkers = new ArrayList<>();
    public int listVersionsPageSize = 1000;
    public boolean failDeleteObjects;
    public Instant modified = Instant.parse("2026-12-12T00:00:00Z");
    public boolean closed;

    public S3Client client() {
        return (S3Client) Proxy.newProxyInstance(S3Client.class.getClassLoader(), new Class<?>[]{S3Client.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getObject" -> {
                        byte[] bytes = objects.get(((GetObjectRequest) args[0]).key());
                        if (bytes == null) throw NoSuchKeyException.builder().statusCode(404).build();
                        yield new ResponseInputStream<>(GetObjectResponse.builder().lastModified(modified)
                                .contentLength((long) bytes.length).build(), AbortableInputStream.create(
                                        new ByteArrayInputStream(bytes), () -> closed = true));
                    }
                    case "listObjectsV2" -> {
                        String prefix = ((ListObjectsV2Request) args[0]).prefix();
                        yield ListObjectsV2Response.builder().contents(objects.entrySet().stream()
                                .filter(item -> item.getKey().startsWith(prefix))
                                .map(item -> S3Object.builder().key(item.getKey()).size((long) item.getValue().length).build())
                                .toList()).build();
                    }
                    case "listObjectVersions" -> listObjectVersions((ListObjectVersionsRequest) args[0]);
                    case "deleteObjects" -> {
                        if (failDeleteObjects) {
                            throw S3Exception.builder().statusCode(500).message("s3 delete failed").build();
                        }
                        for (ObjectIdentifier id : ((DeleteObjectsRequest) args[0]).delete().objects()) {
                            if (id.versionId() == null) {
                                objects.remove(id.key());
                            } else {
                                versions.removeIf(v -> v.key().equals(id.key()) && v.versionId().equals(id.versionId()));
                                deleteMarkers.removeIf(m -> m.key().equals(id.key()) && m.versionId().equals(id.versionId()));
                            }
                        }
                        yield DeleteObjectsResponse.builder().build();
                    }
                    case "close" -> null;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private ListObjectVersionsResponse listObjectVersions(ListObjectVersionsRequest request) {
        String prefix = request.prefix();
        List<ObjectVersion> matchingVersions = versions.stream()
                .filter(v -> v.key().startsWith(prefix)).toList();
        List<DeleteMarkerEntry> matchingMarkers = deleteMarkers.stream()
                .filter(m -> m.key().startsWith(prefix)).toList();
        int start = request.keyMarker() == null ? 0 : Integer.parseInt(request.keyMarker());
        List<ObjectVersion> pageVersions = start < matchingVersions.size()
                ? matchingVersions.subList(start, Math.min(matchingVersions.size(), start + listVersionsPageSize))
                : List.of();
        List<DeleteMarkerEntry> pageMarkers = start == 0 ? matchingMarkers : List.of();
        boolean truncated = start + listVersionsPageSize < matchingVersions.size();
        ListObjectVersionsResponse.Builder builder = ListObjectVersionsResponse.builder()
                .versions(pageVersions)
                .deleteMarkers(pageMarkers)
                .isTruncated(truncated);
        if (truncated) {
            builder.nextKeyMarker(String.valueOf(start + listVersionsPageSize));
            builder.nextVersionIdMarker("v-next");
        }
        return builder.build();
    }
}
