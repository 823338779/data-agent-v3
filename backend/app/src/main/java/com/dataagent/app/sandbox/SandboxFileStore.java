package com.dataagent.app.sandbox;

import com.dataagent.model.sandbox.SandboxFile;
import com.dataagent.model.sandbox.SandboxStorageProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.Delete;
import software.amazon.awssdk.services.s3.model.DeleteObjectsRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ObjectIdentifier;
import software.amazon.awssdk.services.s3.model.S3Object;

import java.nio.charset.StandardCharsets;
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

    public ResponseInputStream<GetObjectResponse> open(UUID userId, UUID runId, String fileName) {
        return client.getObject(GetObjectRequest.builder().bucket(storage.getBucket())
                .key(prefix(userId, runId) + fileName).build());
    }
}
