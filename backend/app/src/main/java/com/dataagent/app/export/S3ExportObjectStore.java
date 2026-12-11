package com.dataagent.app.export;

import com.dataagent.model.config.ExportStorageProperties;
import com.dataagent.tool.export.ExportObjectStore;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ContentDisposition;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.Delete;
import software.amazon.awssdk.services.s3.model.DeleteObjectsRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.ObjectIdentifier;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Object;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** 基于 AWS SDK v2 S3 客户端的对象存储实现，兼容线上 OSS/S3 与本地 MinIO。 */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "app.export", name = "enabled", havingValue = "true")
public class S3ExportObjectStore implements ExportObjectStore {

    private final S3Client s3Client;
    private final S3Presigner s3Presigner;
    private final ExportStorageProperties properties;

    @Override
    public void putBytes(String objectKey, byte[] content, String contentType) {
        PutObjectRequest request = PutObjectRequest.builder()
                .bucket(properties.getBucket())
                .key(objectKey)
                .contentType(contentType)
                .build();
        s3Client.putObject(request, RequestBody.fromBytes(content));
    }

    @Override
    public void putStream(String objectKey, InputStream stream, long contentLength, String contentType) {
        PutObjectRequest request = PutObjectRequest.builder()
                .bucket(properties.getBucket())
                .key(objectKey)
                .contentType(contentType)
                .contentLength(contentLength)
                .build();
        s3Client.putObject(request, RequestBody.fromInputStream(stream, contentLength));
    }

    @Override
    public InputStream getStream(String objectKey) {
        GetObjectRequest request = GetObjectRequest.builder()
                .bucket(properties.getBucket())
                .key(objectKey)
                .build();
        return s3Client.getObject(request);
    }

    @Override
    public byte[] getBytes(String objectKey) throws IOException {
        try (InputStream stream = getStream(objectKey)) {
            return stream.readAllBytes();
        }
    }

    @Override
    public boolean objectExists(String objectKey) {
        try {
            HeadObjectRequest request = HeadObjectRequest.builder()
                    .bucket(properties.getBucket())
                    .key(objectKey)
                    .build();
            s3Client.headObject(request);
            return true;
        } catch (NoSuchKeyException missing) {
            return false;
        }
    }

    @Override
    public Optional<URI> presignDownload(String objectKey, String downloadFileName, Duration ttl) {
        if (!properties.isPresignedDownloadEnabled() || s3Presigner == null) {
            return Optional.empty();
        }
        String disposition = ContentDisposition.attachment()
                .filename(downloadFileName, StandardCharsets.UTF_8)
                .build()
                .toString();
        GetObjectRequest getRequest = GetObjectRequest.builder()
                .bucket(properties.getBucket())
                .key(objectKey)
                .responseContentDisposition(disposition)
                .build();
        GetObjectPresignRequest presignRequest = GetObjectPresignRequest.builder()
                .signatureDuration(ttl)
                .getObjectRequest(getRequest)
                .build();
        return Optional.of(URI.create(s3Presigner.presignGetObject(presignRequest).url().toString()));
    }

    @Override
    public void deletePrefix(String prefix) {
        String continuationToken = null;
        do {
            ListObjectsV2Request.Builder listBuilder = ListObjectsV2Request.builder()
                    .bucket(properties.getBucket())
                    .prefix(prefix);
            if (continuationToken != null) {
                listBuilder.continuationToken(continuationToken);
            }
            ListObjectsV2Response listing = s3Client.listObjectsV2(listBuilder.build());
            List<S3Object> contents = listing.contents();
            if (!contents.isEmpty()) {
                List<ObjectIdentifier> identifiers = new ArrayList<>(contents.size());
                for (S3Object item : contents) {
                    identifiers.add(ObjectIdentifier.builder().key(item.key()).build());
                }
                DeleteObjectsRequest deleteRequest = DeleteObjectsRequest.builder()
                        .bucket(properties.getBucket())
                        .delete(Delete.builder().objects(identifiers).build())
                        .build();
                s3Client.deleteObjects(deleteRequest);
            }
            continuationToken = Boolean.TRUE.equals(listing.isTruncated()) ? listing.nextContinuationToken() : null;
        } while (continuationToken != null);
    }
}
