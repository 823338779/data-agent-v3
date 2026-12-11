package com.dataagent.app.export;

import com.dataagent.model.config.ExportStorageProperties;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectsRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectsResponse;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Object;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class S3ExportObjectStoreTest {

    @Test
    void putBytesGetStreamAndDeletePrefixOperateOnConfiguredBucket() throws IOException {
        StubS3 stub = new StubS3();
        ExportStorageProperties properties = new ExportStorageProperties();
        properties.setBucket("data-agent-exports");
        properties.setEndpoint("http://127.0.0.1:9000");
        properties.setPathStyleAccess(true);

        S3ExportObjectStore store = new S3ExportObjectStore(stub.client(), null, properties);
        byte[] payload = "col1,col2\n1,2\n".getBytes(StandardCharsets.UTF_8);
        store.putBytes("raw/job-1/part-0001.csv", payload, "text/csv");

        assertEquals("data-agent-exports", stub.lastBucket);
        assertArrayEquals(payload, store.getStream("raw/job-1/part-0001.csv").readAllBytes());

        store.deletePrefix("raw/job-1/");
        assertTrue(stub.objects.isEmpty());
    }

    private static final class StubS3 {
        private final Map<String, byte[]> objects = new LinkedHashMap<>();
        private String lastBucket;

        S3Client client() {
            return (S3Client) Proxy.newProxyInstance(
                    S3Client.class.getClassLoader(),
                    new Class<?>[]{S3Client.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "putObject" -> {
                            PutObjectRequest request = (PutObjectRequest) args[0];
                            RequestBody body = (RequestBody) args[1];
                            lastBucket = request.bucket();
                            objects.put(request.key(), body.contentStreamProvider().newStream().readAllBytes());
                            yield PutObjectResponse.builder().build();
                        }
                        case "getObject" -> {
                            GetObjectRequest request = (GetObjectRequest) args[0];
                            byte[] data = objects.get(request.key());
                            yield new ResponseInputStream<>(
                                    GetObjectResponse.builder().contentLength((long) data.length).build(),
                                    AbortableInputStream.create(new ByteArrayInputStream(data)));
                        }
                        case "listObjectsV2" -> {
                            ListObjectsV2Request request = (ListObjectsV2Request) args[0];
                            List<S3Object> matched = new ArrayList<>();
                            for (String key : objects.keySet()) {
                                if (key.startsWith(request.prefix())) {
                                    matched.add(S3Object.builder().key(key).build());
                                }
                            }
                            yield ListObjectsV2Response.builder().contents(matched).isTruncated(false).build();
                        }
                        case "deleteObjects" -> {
                            DeleteObjectsRequest request = (DeleteObjectsRequest) args[0];
                            request.delete().objects().forEach(id -> objects.remove(id.key()));
                            yield DeleteObjectsResponse.builder().build();
                        }
                        default -> throw new UnsupportedOperationException(method.getName());
                    });
        }
    }
}
