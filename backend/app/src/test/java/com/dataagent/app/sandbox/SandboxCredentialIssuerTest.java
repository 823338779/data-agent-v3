package com.dataagent.app.sandbox;

import com.dataagent.model.sandbox.SandboxDockerProperties;
import com.dataagent.model.sandbox.SandboxStorageProperties;
import com.dataagent.model.sandbox.SandboxStsCredentials;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.AssumeRoleRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class SandboxCredentialIssuerTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static ObjectProvider<StsClient> providerOf(StsClient client) {
        StaticListableBeanFactory factory = new StaticListableBeanFactory();
        if (client != null) {
            factory.addBean("stsClient", client);
        }
        return factory.getBeanProvider(StsClient.class);
    }

    @Test
    void fallsBackToDirectStorageCredentialsWhenStsIsNotConfigured() {
        SandboxStorageProperties storage = new SandboxStorageProperties();
        SandboxCredentialIssuer issuer = new SandboxCredentialIssuer(providerOf(null), storage, new SandboxDockerProperties());
        SandboxStsCredentials creds = issuer.issueWorkspaceCredentials(UUID.randomUUID(), "chat_01");
        assertEquals("minioadmin", creds.accessKeyId());
        assertEquals("minioadmin", creds.secretAccessKey());
        assertNull(creds.sessionToken());
    }

    @Test
    void issuesWorkspaceCredentialsScopedToUserSessionWorkspacesPrefix() {
        SandboxStsStub stub = new SandboxStsStub();
        SandboxStorageProperties storage = new SandboxStorageProperties();
        SandboxDockerProperties docker = new SandboxDockerProperties();
        SandboxCredentialIssuer issuer = new SandboxCredentialIssuer(providerOf(stub.client()), storage, docker);
        UUID userId = UUID.fromString("11111111-1111-1111-1111-111111111111");

        SandboxStsCredentials creds = issuer.issueWorkspaceCredentials(userId, "chat_01");

        assertEquals("ASIA-TEST-KEY", creds.accessKeyId());
        assertEquals("test-secret-key", creds.secretAccessKey());
        assertEquals("test-session-token", creds.sessionToken());
        assertEquals(1, stub.requests().size());
        AssumeRoleRequest request = stub.requests().get(0);
        assertEquals(3600, request.durationSeconds());
        assertEquals("arn:aws:iam:::role/data-agent-sandbox", request.roleArn());

        JsonNode policy = JSON.readTree(request.policy());
        JsonNode statements = policy.path("Statement");
        assertEquals(3, statements.size());

        JsonNode objectStmt = statements.get(0);
        assertEquals("arn:aws:s3:::data-agent-exports/11111111-1111-1111-1111-111111111111/chat_01/workspaces/*",
                objectStmt.path("Resource").asString());
        List<String> actions = new ArrayList<>();
        objectStmt.path("Action").forEach(node -> actions.add(node.asString()));
        assertEquals(List.of("s3:GetObject", "s3:PutObject", "s3:DeleteObject",
                "s3:AbortMultipartUpload", "s3:ListMultipartUploadParts"), actions);

        JsonNode listStmt = statements.get(1);
        assertEquals("arn:aws:s3:::data-agent-exports", listStmt.path("Resource").asString());
        assertEquals("s3:ListBucket", listStmt.path("Action").asString());
        List<String> prefixes = new ArrayList<>();
        listStmt.path("Condition").path("StringLike").path("s3:prefix").forEach(node -> prefixes.add(node.asString()));
        assertEquals(List.of(
                "11111111-1111-1111-1111-111111111111/chat_01/workspaces",
                "11111111-1111-1111-1111-111111111111/chat_01/workspaces/*"), prefixes);

        JsonNode locationStmt = statements.get(2);
        assertEquals("arn:aws:s3:::data-agent-exports", locationStmt.path("Resource").asString());
        assertEquals("s3:GetBucketLocation", locationStmt.path("Action").asString());
    }

    @Test
    void extendsDurationWhenActiveDeadlineIsLonger() {
        SandboxStsStub stub = new SandboxStsStub();
        SandboxStorageProperties storage = new SandboxStorageProperties();
        storage.setStsDurationSeconds(3600L);
        SandboxDockerProperties docker = new SandboxDockerProperties();
        docker.setActiveDeadlineSeconds(3600L);
        SandboxCredentialIssuer issuer = new SandboxCredentialIssuer(providerOf(stub.client()), storage, docker);

        issuer.issueWorkspaceCredentials(UUID.randomUUID(), "s-1");

        assertEquals(5400, stub.requests().get(0).durationSeconds());
    }

    @Test
    void issuesUploadCredentialsScopedToRunOutputPrefix() {
        SandboxStsStub stub = new SandboxStsStub();
        SandboxStorageProperties storage = new SandboxStorageProperties();
        SandboxDockerProperties docker = new SandboxDockerProperties();
        SandboxCredentialIssuer issuer = new SandboxCredentialIssuer(providerOf(stub.client()), storage, docker);
        UUID userId = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID runId = UUID.fromString("22222222-2222-2222-2222-222222222222");

        issuer.issueUploadCredentials(userId, runId);

        JsonNode policy = JSON.readTree(stub.requests().get(0).policy());
        JsonNode statements = policy.path("Statement");
        assertEquals(1, statements.size());
        assertEquals("arn:aws:s3:::data-agent-exports/sandbox/11111111-1111-1111-1111-111111111111/22222222-2222-2222-2222-222222222222/*",
                statements.get(0).path("Resource").asString());
        List<String> actions = new ArrayList<>();
        statements.get(0).path("Action").forEach(node -> actions.add(node.asString()));
        assertEquals(List.of("s3:PutObject", "s3:AbortMultipartUpload", "s3:ListMultipartUploadParts"), actions);
    }

    @Test
    void rejectsInvalidSessionId() {
        SandboxStsStub stub = new SandboxStsStub();
        SandboxCredentialIssuer issuer = new SandboxCredentialIssuer(
                providerOf(stub.client()), new SandboxStorageProperties(), new SandboxDockerProperties());
        UUID userId = UUID.randomUUID();
        for (String invalid : List.of("", " ", "../other", "a/b", "a\\b", "x".repeat(101))) {
            assertThrows(IllegalArgumentException.class, () -> issuer.issueWorkspaceCredentials(userId, invalid));
        }
        assertTrue(stub.requests().isEmpty());
    }
}
