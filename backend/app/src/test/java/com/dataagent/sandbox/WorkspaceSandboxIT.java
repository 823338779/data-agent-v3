package com.dataagent.sandbox;

import com.dataagent.app.api.SandboxFileController;
import com.dataagent.app.config.PythonSandboxConfiguration;
import com.dataagent.app.sandbox.SandboxCredentialIssuer;
import com.dataagent.app.sandbox.SandboxFileStore;
import com.dataagent.app.sandbox.SandboxWorkspaceCleaner;
import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.sandbox.SandboxResult;
import com.dataagent.model.sandbox.SandboxStsCredentials;
import com.dataagent.model.tool.AgentTool;
import com.dataagent.tool.sandbox.RunPythonTool;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.ListObjectVersionsRequest;
import software.amazon.awssdk.services.s3.model.ListObjectVersionsResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.core.sync.RequestBody;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** 真实 Docker + MinIO + 宿主机挂载服务的会话工作区端到端验收测试。 */
class WorkspaceSandboxIT {
    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    void persistsWorkspaceAcrossTurnsIsolatesSessionsAndCleansOnDelete() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("app.sandbox.enabled", "true");
        properties.put("app.sandbox.docker.host", required("SANDBOX_TEST_DOCKER_HOST"));
        putIfPresent(properties, "app.sandbox.docker.key-store", "SANDBOX_TEST_DOCKER_KEY_STORE");
        putIfPresent(properties, "app.sandbox.docker.key-store-password", "SANDBOX_TEST_DOCKER_KEY_STORE_PASSWORD");
        putIfPresent(properties, "app.sandbox.docker.trust-store", "SANDBOX_TEST_DOCKER_TRUST_STORE");
        putIfPresent(properties, "app.sandbox.docker.trust-store-password", "SANDBOX_TEST_DOCKER_TRUST_STORE_PASSWORD");
        properties.put("app.sandbox.docker.active-deadline-seconds", "60");
        properties.put("app.sandbox.docker.image", required("SANDBOX_TEST_DOCKER_IMAGE"));
        properties.put("app.sandbox.docker.storage-endpoint", required("SANDBOX_TEST_DOCKER_STORAGE_ENDPOINT"));
        properties.put("app.sandbox.docker.uploader-network", required("SANDBOX_TEST_DOCKER_UPLOADER_NETWORK"));
        properties.put("app.sandbox.storage.endpoint", required("SANDBOX_TEST_S3_ENDPOINT"));
        properties.put("app.sandbox.storage.bucket", required("SANDBOX_TEST_S3_BUCKET"));
        properties.put("app.sandbox.storage.access-key", required("SANDBOX_TEST_S3_ACCESS_KEY"));
        properties.put("app.sandbox.storage.secret-key", required("SANDBOX_TEST_S3_SECRET_KEY"));
        boolean hasSts = putIfPresent(properties, "app.sandbox.storage.sts-access-key", "SANDBOX_TEST_S3_STS_ACCESS_KEY")
                & putIfPresent(properties, "app.sandbox.storage.sts-secret-key", "SANDBOX_TEST_S3_STS_SECRET_KEY");
        if (putIfPresent(properties, "app.sandbox.mount.endpoint", "SANDBOX_TEST_MOUNT_ENDPOINT")) {
            properties.put("app.sandbox.mount.enabled", "true");
            putIfPresent(properties, "app.sandbox.mount.key-store", "SANDBOX_TEST_MOUNT_KEY_STORE");
            putIfPresent(properties, "app.sandbox.mount.key-store-password", "SANDBOX_TEST_MOUNT_KEY_STORE_PASSWORD");
            putIfPresent(properties, "app.sandbox.mount.trust-store", "SANDBOX_TEST_MOUNT_TRUST_STORE");
            putIfPresent(properties, "app.sandbox.mount.trust-store-password", "SANDBOX_TEST_MOUNT_TRUST_STORE_PASSWORD");
        } else {
            properties.put("app.sandbox.mount.enabled", "false");
        }

        UUID userA = UUID.randomUUID();
        UUID userB = UUID.randomUUID();
        String session = "ws-" + UUID.randomUUID();

        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("it", properties));
            context.register(SandboxConfiguration.class, PythonSandboxConfiguration.class, SandboxFileController.class);
            context.scan("com.dataagent.sandbox", "com.dataagent.app.sandbox", "com.dataagent.tool.sandbox");
            context.refresh();

            RunPythonTool tool = context.getBean(RunPythonTool.class);
            SandboxWorkspaceCleaner cleaner = context.getBean(SandboxWorkspaceCleaner.class);
            SandboxCredentialIssuer issuer = context.getBean(SandboxCredentialIssuer.class);

            try {
                // Turn 1: write file in /workspace
                SandboxResult turn1 = run(tool, userA, session,
                        "from pathlib import Path; Path('report.csv').write_text('a,1\\n'); print('turn1')");
                assertEquals("turn1\n", turn1.stdout());

                // Turn 2: immediately read & modify file from Turn 1
                SandboxResult turn2 = run(tool, userA, session,
                        "from pathlib import Path; p = Path('report.csv'); print(p.read_text().strip()); p.write_text('a,2\\n')");
                assertEquals("a,1\n", turn2.stdout());

                // Failure retains already-applied modification
                assertThrows(IllegalStateException.class, () -> run(tool, userA, session,
                        "from pathlib import Path; Path('report.csv').write_text('a,3\\n'); raise RuntimeError('boom')"));
                SandboxResult afterFail = run(tool, userA, session,
                        "from pathlib import Path; print(Path('report.csv').read_text().strip())");
                assertEquals("a,3\n", afterFail.stdout());

                // Isolation: same user different session & another user same session cannot see userA's file
                SandboxResult otherSession = run(tool, userA, session + "-other",
                        "from pathlib import Path; print(Path('report.csv').exists())");
                assertEquals("False\n", otherSession.stdout());
                SandboxResult otherUser = run(tool, userB, session,
                        "from pathlib import Path; print(Path('report.csv').exists())");
                assertEquals("False\n", otherUser.stdout());

                // STS prefix isolation (when STS is configured): scoped credentials for userB cannot access userA's prefix
                if (hasSts) {
                    String userAKey = userA + "/" + session + "/workspaces/report.csv";
                    SandboxStsCredentials scoped = issuer.issueWorkspaceCredentials(userB, session);
                    try (S3Client restricted = S3Client.builder()
                            .endpointOverride(URI.create(required("SANDBOX_TEST_S3_ENDPOINT")))
                            .region(Region.US_EAST_1)
                            .forcePathStyle(true)
                            .credentialsProvider(StaticCredentialsProvider.create(AwsSessionCredentials.create(
                                    scoped.accessKeyId(), scoped.secretAccessKey(), scoped.sessionToken())))
                            .build()) {
                        String bucket = required("SANDBOX_TEST_S3_BUCKET");
                        assertThrows(S3Exception.class, () -> restricted.listObjectsV2(ListObjectsV2Request.builder()
                                .bucket(bucket).prefix(userA + "/" + session + "/workspaces/").build()));
                        assertThrows(S3Exception.class, () -> restricted.getObject(GetObjectRequest.builder()
                                .bucket(bucket).key(userAKey).build()));
                        assertThrows(S3Exception.class, () -> restricted.putObject(PutObjectRequest.builder()
                                .bucket(bucket).key(userAKey).build(), RequestBody.fromString("hack")));
                        assertThrows(S3Exception.class, () -> restricted.deleteObject(DeleteObjectRequest.builder()
                                .bucket(bucket).key(userAKey).build()));
                    }
                }
            } finally {
                cleaner.cleanBeforeSessionDelete(userA, session);
                cleaner.cleanBeforeSessionDelete(userA, session + "-other");
                cleaner.cleanBeforeSessionDelete(userB, session);
            }
            ListObjectVersionsResponse remaining = context.getBean(S3Client.class).listObjectVersions(
                    ListObjectVersionsRequest.builder()
                            .bucket(required("SANDBOX_TEST_S3_BUCKET"))
                            .prefix(userA + "/" + session + "/workspaces/")
                            .build());
            assertTrue(remaining.versions().isEmpty());
            assertTrue(remaining.deleteMarkers().isEmpty());
        }
    }

    private SandboxResult run(RunPythonTool tool, UUID userId, String sessionId, String code) {
        ToolContext ctx = new ToolContext(Map.of(
                AccountToolContext.TOOL_CONTEXT_KEY, new AccountToolContext(userId, "test", "unused", 1L, null),
                AgentTool.SESSION_ID, sessionId));
        return json.readValue(tool.call(json.writeValueAsString(Map.of("code", code)), ctx), SandboxResult.class);
    }

    private boolean putIfPresent(Map<String, Object> properties, String key, String envName) {
        String value = System.getenv(envName);
        if (value != null && !value.isBlank()) {
            properties.put(key, value);
            return true;
        }
        return false;
    }

    private String required(String name) {
        String value = System.getenv(name);
        assertNotNull(value, "请设置 " + name + "，仅连接专用测试环境");
        return value;
    }
}
