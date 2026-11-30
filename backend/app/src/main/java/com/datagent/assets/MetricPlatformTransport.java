package com.datagent.assets;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.McpHttpClientTransportAuthorizationException;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** 使用当前 Agent 账号绑定的静态凭据访问平台的无状态 MCP 端点。 */
@Component
class MetricPlatformTransport {
    private static final String MCP = "/api/mcp";
    private static final String BEARER = "Bearer ", CODE = "code";
    private static final String CHANGED = "DEPLOYMENT_CHANGED", UNDEPLOYED = "UNDEPLOYED", FORBIDDEN = "FORBIDDEN";
    private static final String MISSING = "NOT_FOUND", INVALID = "INVALID_ARGUMENT", UNAVAILABLE = "UNAVAILABLE";
    private static final Set<String> KNOWN_ERRORS = Set.of(CHANGED, UNDEPLOYED, FORBIDDEN, MISSING, INVALID, UNAVAILABLE,
            "SOURCE_UNAVAILABLE", "ARTIFACT_UNAVAILABLE", "RESOURCE_NOT_FOUND", "RESULT_TOO_LARGE", "INVALID_CURSOR");
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final int MAX_MCP_BYTES = 2 * 1024 * 1024;

    /** 后端 JSON 编解码器。 */
    private final ObjectMapper json;
    /** 平台服务根地址，凭据和 MCP 请求均固定发送至该平台。 */
    private final URI base;
    /** 逐次获取当前账号的静态凭据，轮换后下次调用立即可见。 */
    private final PlatformBindingService bindings;

    MetricPlatformTransport(ObjectMapper json, @Value("${agent.platform.url:http://127.0.0.1:8090}") URI base,
                            PlatformBindingService bindings) {
        this.json = json;
        this.base = base;
        this.bindings = bindings;
    }

    JsonNode call(String tool, Map<String, Object> arguments) {
        // 每次调用使用独立 MCP 会话，SDK 处理握手、工具发现和 Streamable HTTP 帧。
        String currentToken = bindings.credential();
        HttpClientStreamableHttpTransport transport = HttpClientStreamableHttpTransport.builder(base.toString())
                .endpoint(MCP).openConnectionOnStartup(false).connectTimeout(TIMEOUT).maxResponseSize(MAX_MCP_BYTES)
                .customizeClient(client -> client.followRedirects(HttpClient.Redirect.NEVER))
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
            throw transportFailure(failure);
        }
    }

    private static PlatformBindingFailure transportFailure(RuntimeException failure) {
        // SDK 异常可能包含 Authorization。只读取数值状态，且从不写回旧凭据状态。
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof McpHttpClientTransportAuthorizationException denied) {
                if (denied.getResponseInfo().statusCode() == 401) return PlatformBindingService.invalidCredential();
                return new PlatformBindingFailure(HttpStatus.FORBIDDEN, PlatformBindingFailure.DENIED,
                        "当前指标平台身份无权执行此请求");
            }
        }
        return PlatformBindingFailure.unavailable();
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
