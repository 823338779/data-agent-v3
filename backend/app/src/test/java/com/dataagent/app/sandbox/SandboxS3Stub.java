package com.dataagent.app.sandbox;

import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.*;

import java.io.ByteArrayInputStream;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

public final class SandboxS3Stub {
    public final Map<String, byte[]> objects = new HashMap<>();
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
                    case "deleteObjects" -> {
                        ((DeleteObjectsRequest) args[0]).delete().objects().forEach(id -> objects.remove(id.key()));
                        yield DeleteObjectsResponse.builder().build();
                    }
                    case "close" -> null;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }
}
