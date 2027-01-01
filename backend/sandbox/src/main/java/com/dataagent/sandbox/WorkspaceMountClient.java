package com.dataagent.sandbox;

import com.dataagent.model.sandbox.SandboxMountProperties;
import com.dataagent.model.sandbox.SandboxStsCredentials;
import com.dataagent.model.sandbox.WorkspaceMountLease;
import com.dataagent.model.sandbox.WorkspaceSessionLockState;
import lombok.RequiredArgsConstructor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Docker 宿主机受信任挂载服务客户端（双向 TLS）。 */
@RequiredArgsConstructor
public class WorkspaceMountClient {
    private static final Pattern SESSION_ID_PATTERN = Pattern.compile("[a-zA-Z0-9_-]{1,100}");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final HttpClient http;
    private final URI endpoint;
    private final SandboxMountProperties properties;

    public WorkspaceMountLease mount(UUID userId, String sessionId, UUID runId,
            SandboxStsCredentials credentials, long deadline) throws InterruptedException {
        validateSessionId(sessionId);
        Map<String, Object> credsBody = new LinkedHashMap<>();
        credsBody.put("accessKeyId", credentials.accessKeyId());
        credsBody.put("secretAccessKey", credentials.secretAccessKey());
        credsBody.put("sessionToken", credentials.sessionToken());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("userId", userId.toString());
        body.put("sessionId", sessionId);
        body.put("runId", runId.toString());
        body.put("credentials", credsBody);
        long timeoutNanos = Math.min(remainingNanos(deadline),
                TimeUnit.SECONDS.toNanos(properties.getRequestTimeoutSeconds()));
        HttpResponse<byte[]> response = send("POST", "/v1/mounts", JSON.writeValueAsBytes(body), timeoutNanos);
        int status = response.statusCode();
        if (status == 409) {
            throw new WorkspaceMountConflictException("当前会话工作区正在执行或存在待恢复写入，请稍后重试");
        }
        if (status < 200 || status >= 300) {
            throw new IllegalStateException("工作区挂载失败，状态码 " + status);
        }
        JsonNode json = JSON.readTree(response.body());
        return new WorkspaceMountLease(UUID.fromString(json.path("runId").asString()), json.path("hostPath").asString());
    }

    public void unmount(UUID runId, long deadline) throws InterruptedException {
        long timeoutNanos = TimeUnit.SECONDS.toNanos(
                (long) properties.getFlushTimeoutSeconds() + properties.getRequestTimeoutSeconds());
        HttpResponse<byte[]> response = send("POST", "/v1/mounts/" + runId + "/unmount", new byte[0], timeoutNanos);
        int status = response.statusCode();
        if (status < 200 || status >= 300) {
            throw new IllegalStateException("工作区回写或卸载失败，状态码 " + status);
        }
    }

    public WorkspaceSessionLockState sessionStatus(UUID userId, String sessionId) {
        validateSessionId(sessionId);
        try {
            long timeoutNanos = TimeUnit.SECONDS.toNanos(properties.getRequestTimeoutSeconds());
            HttpResponse<byte[]> response = send("GET", "/v1/sessions/" + userId + "/" + sessionId + "/status",
                    new byte[0], timeoutNanos);
            int status = response.statusCode();
            if (status < 200 || status >= 300) {
                throw new IllegalStateException("查询工作区状态失败，状态码 " + status);
            }
            JsonNode json = JSON.readTree(response.body());
            return WorkspaceSessionLockState.valueOf(json.path("state").asString());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("查询工作区状态中断", interrupted);
        }
    }

    private void validateSessionId(String sessionId) {
        if (sessionId == null || !SESSION_ID_PATTERN.matcher(sessionId).matches()) {
            throw new IllegalArgumentException("无效的会话标识");
        }
    }

    private long remainingNanos(long deadline) {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
            throw new IllegalStateException("工作区挂载超时");
        }
        return remaining;
    }

    private HttpResponse<byte[]> send(String method, String path, byte[] body, long timeoutNanos)
            throws InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(endpoint.resolve(path))
                .timeout(Duration.ofNanos(timeoutNanos))
                .header("Content-Type", "application/json")
                .method(method, body.length == 0 ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofByteArray());
        } catch (HttpTimeoutException timeoutFailure) {
            throw new IllegalStateException("工作区挂载服务请求超时");
        } catch (IOException failure) {
            throw new IllegalStateException("工作区挂载服务连接失败");
        }
    }
}
