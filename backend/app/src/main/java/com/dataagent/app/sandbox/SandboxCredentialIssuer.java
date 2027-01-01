package com.dataagent.app.sandbox;

import com.dataagent.model.sandbox.SandboxDockerProperties;
import com.dataagent.model.sandbox.SandboxStorageProperties;
import com.dataagent.model.sandbox.SandboxStsCredentials;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.AssumeRoleRequest;
import software.amazon.awssdk.services.sts.model.Credentials;
import tools.jackson.databind.json.JsonMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/** 向 MinIO STS 签发严格限定到单会话工作区或单次导出前缀的临时凭证。 */
@Component
@ConditionalOnProperty(prefix = "app.sandbox", name = "enabled", havingValue = "true")
@RequiredArgsConstructor
public class SandboxCredentialIssuer {
    private static final Pattern SESSION_ID_PATTERN = Pattern.compile("[a-zA-Z0-9_-]{1,100}");
    private static final long CLEANUP_MARGIN_SECONDS = 1800L;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final ObjectProvider<StsClient> stsClientProvider;
    private final SandboxStorageProperties storage;
    private final SandboxDockerProperties docker;

    public static String workspacePrefix(UUID userId, String sessionId) {
        validateSessionId(sessionId);
        return userId + "/" + sessionId + "/workspaces/";
    }

    public static void validateSessionId(String sessionId) {
        if (sessionId == null || !SESSION_ID_PATTERN.matcher(sessionId).matches()) {
            throw new IllegalArgumentException("无效的会话标识");
        }
    }

    public SandboxStsCredentials issueWorkspaceCredentials(UUID userId, String sessionId) {
        validateSessionId(sessionId);
        String bucket = storage.getBucket();
        String basePrefix = userId + "/" + sessionId + "/workspaces";
        String policy = JSON.writeValueAsString(Map.of(
                "Version", "2012-10-17",
                "Statement", List.of(
                        statement("Allow",
                                List.of("s3:GetObject", "s3:PutObject", "s3:DeleteObject",
                                        "s3:AbortMultipartUpload", "s3:ListMultipartUploadParts"),
                                "arn:aws:s3:::" + bucket + "/" + basePrefix + "/*",
                                null),
                        statement("Allow",
                                "s3:ListBucket",
                                "arn:aws:s3:::" + bucket,
                                Map.of("StringLike", Map.of("s3:prefix", List.of(basePrefix, basePrefix + "/*")))),
                        statement("Allow",
                                "s3:GetBucketLocation",
                                "arn:aws:s3:::" + bucket,
                                null))));
        return assume("ws-" + userId, policy);
    }

    public SandboxStsCredentials issueUploadCredentials(UUID userId, UUID runId) {
        String bucket = storage.getBucket();
        String policy = JSON.writeValueAsString(Map.of(
                "Version", "2012-10-17",
                "Statement", List.of(
                        statement("Allow",
                                List.of("s3:PutObject", "s3:AbortMultipartUpload", "s3:ListMultipartUploadParts"),
                                "arn:aws:s3:::" + bucket + "/sandbox/" + userId + "/" + runId + "/*",
                                null))));
        return assume("up-" + runId, policy);
    }

    private SandboxStsCredentials assume(String sessionName, String policy) {
        StsClient stsClient = stsClientProvider.getIfAvailable();
        if (stsClient == null) {
            return new SandboxStsCredentials(storage.getAccessKey(), storage.getSecretKey(), null, null);
        }
        int duration = (int) Math.max(storage.getStsDurationSeconds(),
                docker.getActiveDeadlineSeconds() + CLEANUP_MARGIN_SECONDS);
        Credentials credentials = stsClient.assumeRole(AssumeRoleRequest.builder()
                .roleArn(storage.getStsRoleArn())
                .roleSessionName(sessionName)
                .durationSeconds(duration)
                .policy(policy)
                .build()).credentials();
        return new SandboxStsCredentials(
                credentials.accessKeyId(),
                credentials.secretAccessKey(),
                credentials.sessionToken(),
                credentials.expiration());
    }

    private Map<String, Object> statement(String effect, Object action, String resource, Map<String, Object> condition) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("Effect", effect);
        result.put("Action", action);
        result.put("Resource", resource);
        if (condition != null) {
            result.put("Condition", condition);
        }
        return result;
    }
}
