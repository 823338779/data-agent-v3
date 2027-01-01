package com.dataagent.sandbox;

import com.dataagent.model.sandbox.SandboxDockerProperties;
import lombok.RequiredArgsConstructor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

/** Docker Engine API v1.45；所有执行请求共享调用的截止时间。 */
@RequiredArgsConstructor
public class DockerEngineClient {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final HttpClient http;
    private final URI host;
    private final SandboxDockerProperties properties;

    JsonNode command(String method, String path, Object body, long deadline) throws InterruptedException {
        byte[] response = request(method, path, body == null ? new byte[0] : JSON.writeValueAsBytes(body),
                "application/json", deadline);
        return response.length == 0 ? JSON.createObjectNode() : JSON.readTree(response);
    }

    void uploadScript(String container, String code, long deadline) throws InterruptedException {
        request("PUT", "/containers/" + container + "/archive?path=/work", PythonScriptArchive.create(code),
                "application/x-tar", deadline);
    }

    void initWorkspaceDir(String container, long deadline) throws InterruptedException {
        request("PUT", "/containers/" + container + "/archive?path=/workspace", PythonScriptArchive.createWorkspaceDir(),
                "application/x-tar", deadline);
    }

    String logs(String container, long deadline) throws InterruptedException {
        byte[] response = request("GET", "/containers/" + container + "/logs?stdout=true&stderr=true",
                new byte[0], "application/json", deadline);
        ByteBuffer frames = ByteBuffer.wrap(response);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        while (frames.hasRemaining()) {
            frames.getInt();
            int length = frames.getInt();
            output.write(response, frames.position(), length);
            frames.position(frames.position() + length);
        }
        return output.toString(StandardCharsets.UTF_8).strip();
    }

    long remainingNanos(long deadline) {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) throw new IllegalStateException("沙箱执行超时");
        return remaining;
    }

    private byte[] request(String method, String path, byte[] body, String contentType, long deadline)
            throws InterruptedException {
        long timeout = Math.min(remainingNanos(deadline), TimeUnit.SECONDS.toNanos(properties.getRequestTimeoutSeconds()));
        HttpRequest request = HttpRequest.newBuilder(host.resolve("/v1.45" + path))
                .timeout(Duration.ofNanos(timeout)).header("Content-Type", contentType)
                .method(method, body.length == 0 ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofByteArray(body)).build();
        try {
            HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            remainingNanos(deadline);
            int status = response.statusCode();
            if ("DELETE".equals(method) && status == 404) return new byte[0];
            if (status < 200 || status >= 300) {
                throw new IllegalStateException("Docker Engine 请求失败，状态码 " + status);
            }
            return response.body();
        } catch (HttpTimeoutException timeoutFailure) {
            throw new IllegalStateException("沙箱执行或 Docker Engine 请求超时");
        } catch (IOException failure) {
            throw new IllegalStateException("Docker Engine 连接失败");
        }
    }
}
