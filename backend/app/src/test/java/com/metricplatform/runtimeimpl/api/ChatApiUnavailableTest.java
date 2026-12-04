package com.metricplatform.runtimeimpl.api;

import com.metricplatform.runtimeimpl.PostgresSupport;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.List;

import org.junit.jupiter.api.Test;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证未配置模型时的公开配置、请求校验和 HTTP 状态码。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"app.chat.api-key=", "app.chat.model="})
class ChatApiUnavailableTest extends PostgresSupport {

    /** 通过 HTTP 访问随机端口上的真实聊天 API。 */
    private final HttpClient client = HttpClient.newHttpClient();

    /** 编码请求并验证响应的公开字段。 */
    private final JsonMapper json = JsonMapper.builder().build();

    /** 当前测试应用监听的 HTTP 端口。 */
    @LocalServerPort
    private int port;

    @Test
    void configurationExplainsMissingModelSettingsWithoutExposingCredentials() throws Exception {
        HttpResponse<String> response = this.client.send(HttpRequest.newBuilder(uri("/api/config")).GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode configuration = this.json.readTree(response.body());
        assertThat(configuration.get("configured").asBoolean()).isFalse();
        assertThat(configuration.get("missing").toString()).contains("AI_API_KEY", "AI_MODEL");
        assertThat(configuration.propertyNames()).containsExactlyInAnyOrder(
                "configured", "model", "baseUrl", "maxIterations", "missing", "tools");
        assertThat(configuration.has("apiKey")).isFalse();
        assertThat(configuration.get("tools").toString()).contains("calculate", "currentTime");
    }

    @Test
    void streamReturnsServiceUnavailableBeforeStartingWhenNotConfigured() throws Exception {
        HttpResponse<String> response = post("/api/chat/stream", Map.of("sessionId", "session", "message", "你好"));
        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(this.json.readTree(response.body()).get("code").asString()).isEqualTo("MODEL_NOT_CONFIGURED");
        assertThat(response.headers().firstValue("content-type").orElse("")).contains("application/json");
    }

    @Test
    void invalidInputIsRejectedBeforeModelConfigurationIsChecked() throws Exception {
        for (Map<String, String> request : List.of(
                Map.of("sessionId", "session", "message", " "),
                Map.of("sessionId", "bad session", "message", "你好"),
                Map.of("sessionId", "session", "message", "a".repeat(16001)))) {
            HttpResponse<String> response = post("/api/chat/stream", request);
            assertThat(response.statusCode()).isEqualTo(400);
            assertThat(this.json.readTree(response.body()).get("code").asString()).isEqualTo("INVALID_REQUEST");
        }
    }

    @Test
    void malformedJsonReturnsAClientErrorWithoutEchoingTheBody() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(uri("/api/chat/stream"))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("SECRET-bad-json"))
                .build();

        HttpResponse<String> response = this.client.send(request, HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(response.body()).doesNotContain("SECRET-bad-json", "Exception", "stackTrace");
    }

    private HttpResponse<String> post(String path, Map<String, String> payload) throws Exception {
        return this.client.send(HttpRequest.newBuilder(uri(path)).header("Content-Type", "application/json")
                .header("Accept", path.endsWith("/stream") ? "text/event-stream" : "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(this.json.writeValueAsString(payload))).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + this.port + path);
    }
}
