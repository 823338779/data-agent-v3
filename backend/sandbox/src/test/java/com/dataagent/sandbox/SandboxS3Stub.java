package com.dataagent.sandbox;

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
    public int listObjectVersionsCalls;
    public final List<String> seenKeyMarkers = new ArrayList<>();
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
                                .map(item -> S3Object.builder()
                                        .key(item.getKey())
                                        .size((long) item.getValue().length)
                                        .eTag("\"" + java.util.Arrays.hashCode(item.getValue()) + "\"")
                                        .lastModified(modified)
                                        .build())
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
        listObjectVersionsCalls++;
        if (request.keyMarker() != null) {
            seenKeyMarkers.add(request.keyMarker());
        }
        String prefix = request.prefix();
        List<ObjectVersion> matchingVersions = versions.stream()
                .filter(v -> v.key().startsWith(prefix))
                .sorted(java.util.Comparator.comparing(ObjectVersion::key).thenComparing(ObjectVersion::versionId))
                .toList();
        List<DeleteMarkerEntry> matchingMarkers = deleteMarkers.stream()
                .filter(m -> m.key().startsWith(prefix)).toList();
        List<ObjectVersion> filtered = request.keyMarker() == null ? matchingVersions
                : matchingVersions.stream().filter(v -> v.key().compareTo(request.keyMarker()) > 0
                        || (v.key().equals(request.keyMarker()) && v.versionId().compareTo(request.versionIdMarker()) > 0)).toList();
        List<ObjectVersion> pageVersions = filtered.subList(0, Math.min(filtered.size(), listVersionsPageSize));
        List<DeleteMarkerEntry> pageMarkers = request.keyMarker() == null ? matchingMarkers : List.of();
        boolean truncated = filtered.size() > listVersionsPageSize;
        ListObjectVersionsResponse.Builder builder = ListObjectVersionsResponse.builder()
                .versions(pageVersions)
                .deleteMarkers(pageMarkers)
                .isTruncated(truncated);
        if (truncated) {
            ObjectVersion last = pageVersions.get(pageVersions.size() - 1);
            builder.nextKeyMarker(last.key());
            builder.nextVersionIdMarker(last.versionId());
        }
        return builder.build();
    }
}
