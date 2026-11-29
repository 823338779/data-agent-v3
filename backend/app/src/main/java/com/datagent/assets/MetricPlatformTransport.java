package com.datagent.assets;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** 使用后端配置的固定只读身份访问平台的无状态 MCP 端点。 */
@Component
class MetricPlatformTransport {
    private static final String LOGIN = "/api/v1/auth/token", MCP = "/api/mcp", POST = "POST";
    private static final String USER = "username", PASSWORD = "password", ACCESS_TOKEN = "accessToken";
    private static final String EXPIRES_IN = "expiresIn", IDENTITY = "identity", ROLE = "role", READ_ONLY = "READ_ONLY";
    private static final String BEARER = "Bearer ", CODE = "code";
    private static final String CHANGED = "DEPLOYMENT_CHANGED", UNDEPLOYED = "UNDEPLOYED", FORBIDDEN = "FORBIDDEN";
    private static final String MISSING = "NOT_FOUND", INVALID = "INVALID_ARGUMENT", UNAVAILABLE = "UNAVAILABLE";
    private static final Set<String> KNOWN_ERRORS = Set.of(CHANGED, UNDEPLOYED, FORBIDDEN, MISSING, INVALID, UNAVAILABLE,
            "SOURCE_UNAVAILABLE", "ARTIFACT_UNAVAILABLE", "RESOURCE_NOT_FOUND", "RESULT_TOO_LARGE", "INVALID_CURSOR");
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final int MAX_LOGIN_BYTES = 16 * 1024, MAX_MCP_BYTES = 2 * 1024 * 1024;

    /** 后端 JSON 编解码器。 */
    private final ObjectMapper json;
    /** 平台服务根地址，凭据和 MCP 请求均固定发送至该平台。 */
    private final URI base;
    /** 平台只读账号的登录名。 */
    private final String username;
    /** 只在登录请求体中使用的后端密码。 */
    private final String password;
    /** 当前已验证只读角色的令牌，在同步的登录方法内更新。 */
    private String token;
    /** 提前刷新令牌的时间。 */
    private Instant refreshAt = Instant.MIN;

    MetricPlatformTransport(ObjectMapper json, @Value("${agent.platform.url:http://127.0.0.1:8090}") URI base,
            @Value("${agent.platform.username:}") String username, @Value("${agent.platform.password:}") String password) {
        this.json = json;
        this.base = base;
        this.username = username;
        this.password = password;
    }

    JsonNode call(String tool, Map<String, Object> arguments) {
        // 每次调用使用独立 MCP 会话，SDK 处理握手、工具发现和 Streamable HTTP 帧。
        String currentToken = accessToken();
        HttpClientStreamableHttpTransport transport = HttpClientStreamableHttpTransport.builder(base.toString())
                .endpoint(MCP).openConnectionOnStartup(false).connectTimeout(TIMEOUT).maxResponseSize(MAX_MCP_BYTES)
                .requestBuilder(HttpRequest.newBuilder().timeout(TIMEOUT).header(HttpHeaders.AUTHORIZATION, BEARER + currentToken))
                .build();
        try (McpSyncClient client = McpClient.sync(transport).requestTimeout(TIMEOUT).initializationTimeout(TIMEOUT)
                .enableCallToolSchemaCaching(true).build()) {
            client.initialize();
            client.listTools();
            CallToolResult result = client.callTool(new CallToolRequest(tool, arguments));
            if (Boolean.TRUE.equals(result.isError())) throw toolError(result);
            JsonNode output = json.valueToTree(result.structuredContent());
            if (!output.isObject()) throw invalidResponse();
            return output;
        } catch (ResponseStatusException failure) {
            throw failure;
        } catch (RuntimeException failure) {
            // 令牌可能提前撤销。后续请求重新认证，避免把传输异常内的凭据或原始正文传给调用方。
            synchronized (this) {
                if (currentToken.equals(token)) refreshAt = Instant.MIN;
            }
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "无法连接指标平台或读取工具回执");
        }
    }

    private synchronized String accessToken() {
        if (Instant.now().isBefore(refreshAt)) return token;
        if (username.isBlank() || password.isBlank()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "尚未配置指标平台只读账号");
        }
        // 禁用重定向，限制读取时间及字节数，登录失败时仅返回本地诊断。
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) base.resolve(LOGIN).toURL().openConnection();
            connection.setRequestMethod(POST);
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout((int) TIMEOUT.toMillis());
            connection.setReadTimeout((int) TIMEOUT.toMillis());
            connection.setRequestProperty(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE);
            connection.setDoOutput(true);
            try (OutputStream body = connection.getOutputStream()) {
                json.writeValue(body, Map.of(USER, username, PASSWORD, password));
            }
            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) throw invalidResponse();
            try (InputStream body = connection.getInputStream()) {
                byte[] bytes = body.readNBytes(MAX_LOGIN_BYTES + 1);
                if (bytes.length > MAX_LOGIN_BYTES) throw invalidResponse();
                JsonNode login = json.readTree(bytes);
                String issued = login.path(ACCESS_TOKEN).asString("");
                long lifetime = login.path(EXPIRES_IN).asLong(0);
                if (issued.isBlank() || lifetime <= 0 || !READ_ONLY.equals(login.path(IDENTITY).path(ROLE).asString(""))) {
                    throw invalidResponse();
                }
                token = issued;
                refreshAt = Instant.now().plusSeconds(Math.max(0, lifetime - 30));
                return token;
            }
        } catch (IOException | RuntimeException failure) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "指标平台只读账号认证失败");
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private ResponseStatusException toolError(CallToolResult result) {
        // 只识别平台公开业务码，上游消息可能包含内部地址或调试信息。
        if (result.content() != null && !result.content().isEmpty() && result.content().getFirst() instanceof TextContent text) {
            String code = json.readTree(text.text()).path(CODE).asString("");
            if (KNOWN_ERRORS.contains(code)) {
                HttpStatus status = switch (code) {
                    case CHANGED, UNDEPLOYED -> HttpStatus.CONFLICT;
                    case FORBIDDEN -> HttpStatus.FORBIDDEN;
                    case MISSING -> HttpStatus.NOT_FOUND;
                    case INVALID -> HttpStatus.BAD_REQUEST;
                    default -> HttpStatus.BAD_GATEWAY;
                };
                return new ToolFailure(status, code);
            }
        }
        return invalidResponse();
    }

    static final class ToolFailure extends ResponseStatusException {
        /** 可公开的工具业务状态。 */
        private final String code;

        ToolFailure(HttpStatus status, String code) {
            super(status, "指标平台返回 " + code);
            this.code = code;
        }

        String code() { return code; }
    }

    static ResponseStatusException invalidResponse() {
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY, "指标平台回执与请求不符");
    }
}
