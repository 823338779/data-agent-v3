package com.datagent.assets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.datagent.tool.git.GitSourceResolver.Source;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class MetricPlatformClientTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final UUID ENV = UUID.randomUUID(), BUILD = UUID.randomUUID();
    private static final String LIST = "list_query_environments", SOURCE = "get_query_environment_source";
    private static final String REPO = "https://git.example.test/catalog.git", BRANCH = "main", SHA = "e".repeat(40);
    private static final String USER = "reader", PASSWORD = "test-password", TOKEN = "unit-test-token";
    private static final String READ_ONLY = "READ_ONLY", MANAGER = "TENANT_MANAGER";
    private static final String JSON_TYPE = "application/json", SSE = "text/event-stream";
    private static final String ENV_KEY = "environmentId", NAME = "name", ITEMS = "items";
    private static final String PARAMS = "params", TYPE = "type", TEXT = "text", ARGUMENTS = "arguments";
    private static final String DEPLOYMENT_CHANGED = "DEPLOYMENT_CHANGED", DIAGNOSTIC = "internal-private-diagnostic";
    private static final String INITIALIZE = "initialize", INITIALIZED = "notifications/initialized", TOOLS = "tools/list";
    private static final String CALL = "tools/call", METHOD = "method", PROTOCOL = "protocolVersion";

    private static final String TOKEN_ENDPOINT = "/api/v1/auth/token", MCP_ENDPOINT = "/api/mcp", HOST = "127.0.0.1", BASE = "http://127.0.0.1:";
    private static final String ENV_NAME = "测试", STATE = "state", UNDEPLOYED = "UNDEPLOYED", REPO_KEY = "repository", BRANCH_KEY = "branchName";
    private static final String COMMIT_KEY = "activeCommitSha", ACTIVE_BUILD = "activeBuildId";
    private static final String USERNAME = "username", PASSWORD_KEY = "password", ACCESS_TOKEN = "accessToken", IDENTITY = "identity", ROLE = "role";
    private static final String EXPIRES = "expiresIn", TOKEN_TYPE = "tokenType", BEARER = "Bearer", PREFIX = "Bearer ";
    private static final String AUTHORIZATION = "Authorization", CONTENT_TYPE = "Content-Type", POST = "POST";
    private static final String TOOLS_KEY = "tools", CAPABILITIES = "capabilities", SERVER_INFO = "serverInfo", VERSION = "version", ONE = "1", SERVER = "test-platform";
    private static final String INPUT_SCHEMA = "inputSchema", OUTPUT_SCHEMA = "outputSchema", OBJECT = "object", ERROR = "isError", CONTENT = "content";
    private static final String STRUCTURED = "structuredContent", CODE = "code", MESSAGE = "message", RPC = "jsonrpc", V2 = "2.0", ID = "id", RESULT = "result";
    private static final String SSE_MESSAGE = "event: message\ndata: ", END_EVENT = "\n\n";

    /** 本机模拟的鉴权与无状态 MCP 服务。 */
    private HttpServer server;
    /** 通过生产客户端调用真实 HTTP 传输。 */
    private MetricPlatformClient client;
    /** 登录次数用于验证只读令牌缓存。 */
    private final AtomicInteger logins = new AtomicInteger();
    /** 服务端收到的已认证 JSON-RPC 消息。 */
    private final List<JsonNode> messages = new CopyOnWriteArrayList<>();
    /** 单个测试选择的工具回执。 */
    private volatile Map<String, Object> output = Map.of();
    /** 模拟受控平台业务失败。 */
    private volatile boolean toolError;
    /** 登录回执中的账号角色。 */
    private volatile String role = READ_ONLY;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(HOST, 0), 0);
        server.createContext(TOKEN_ENDPOINT, this::login);
        server.createContext(MCP_ENDPOINT, this::mcp);
        server.start();
        URI base = URI.create(BASE + server.getAddress().getPort());
        client = new MetricPlatformClient(new MetricPlatformTransport(JSON, base, USER, PASSWORD));
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void listsUndeployedEnvironmentsAndUsesActiveSourceFromSelectedEnvironment() {
        output = Map.of(ITEMS, List.of(Map.of(ENV_KEY, ENV, NAME, ENV_NAME, STATE, UNDEPLOYED)));
        assertThat(new EnvironmentController(client).environments())
                .containsExactly(new MetricPlatformClient.Environment(ENV, ENV_NAME));
        output = source(ENV, SHA);
        assertThat(client.source(ENV)).isEqualTo(new Source(REPO, BRANCH, SHA, BUILD));
        assertThat(logins).hasValue(1);
        assertThat(messages.stream().map(message -> message.path(METHOD).stringValue()))
                .containsSubsequence(INITIALIZE, INITIALIZED, TOOLS, CALL);
        assertThat(lastArguments()).isEqualTo(JSON.valueToTree(Map.of(ENV_KEY, ENV)));
    }

    @Test
    void resolvesOnlyTheBoundReadyEnvironment() {
        UUID other = UUID.randomUUID();
        output = Map.of(ITEMS, List.of(
                Map.of(ENV_KEY, other, NAME, ENV_NAME, STATE, "READY", ACTIVE_BUILD, UUID.randomUUID()),
                Map.of(ENV_KEY, ENV, NAME, ENV_NAME, STATE, "READY", ACTIVE_BUILD, BUILD)));
        assertThat(client.activeBuild(ENV)).isEqualTo(BUILD);
        assertThat(lastArguments().isEmpty()).isTrue();
        output = Map.of(ITEMS, List.of(Map.of(ENV_KEY, ENV, STATE, UNDEPLOYED)));
        assertThatThrownBy(() -> client.activeBuild(ENV)).isInstanceOf(IllegalStateException.class);
        output = Map.of(ITEMS, List.of(Map.of(ENV_KEY, other, STATE, "READY", ACTIVE_BUILD, BUILD)));
        assertThatThrownBy(() -> client.activeBuild(ENV)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void rejectsWrongSourceAndTruncatedCommit() {
        output = source(UUID.randomUUID(), SHA);
        assertThatThrownBy(() -> client.source(ENV)).isInstanceOf(ResponseStatusException.class);
        output = source(ENV, SHA.substring(0, 12));
        assertThatThrownBy(() -> client.source(ENV)).isInstanceOf(ResponseStatusException.class);
    }

    @Test
    void reportsPublicToolCodeWithoutPlatformDiagnostics() {
        toolError = true;
        assertThatThrownBy(() -> client.source(ENV)).isInstanceOfSatisfying(ResponseStatusException.class, error -> {
            assertThat(error.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(error.getReason()).contains(DEPLOYMENT_CHANGED).doesNotContain(DIAGNOSTIC, PASSWORD, TOKEN);
        });
        // 工具端只接收同一公开说明，无需依赖 HTTP 异常类型。
        assertThatThrownBy(() -> new PlatformGitSourceResolver(client).resolve(ENV))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining(DEPLOYMENT_CHANGED)
                .hasMessageNotContaining(DIAGNOSTIC).hasMessageNotContaining(PASSWORD).hasMessageNotContaining(TOKEN);
    }

    @Test
    void rejectsManagerCredentialBeforeIssuingAnyMcpRequest() {
        role = MANAGER;
        assertThatThrownBy(client::environments).isInstanceOfSatisfying(ResponseStatusException.class, error -> {
            assertThat(error.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
            assertThat(error.getReason()).doesNotContain(USER, PASSWORD, TOKEN);
        });
        assertThat(messages).isEmpty();
    }

    private static Map<String, Object> source(UUID id, String commit) {
        return Map.of(ENV_KEY, id, REPO_KEY, REPO, BRANCH_KEY, BRANCH, COMMIT_KEY, commit, ACTIVE_BUILD, BUILD);
    }

    private JsonNode lastArguments() {
        return messages.stream().filter(m -> CALL.equals(m.path(METHOD).stringValue())).toList().getLast().path(PARAMS).path(ARGUMENTS);
    }

    private void login(HttpExchange request) throws IOException {
        try (request) {
            JsonNode input = JSON.readTree(request.getRequestBody());
            if (!input.equals(JSON.valueToTree(Map.of(USERNAME, USER, PASSWORD_KEY, PASSWORD)))) {
                request.sendResponseHeaders(401, -1);
                return;
            }
            logins.incrementAndGet();
            send(request, JSON_TYPE, JSON.writeValueAsString(Map.of(ACCESS_TOKEN, TOKEN, IDENTITY, Map.of(ROLE, role),
                    EXPIRES, 36000, TOKEN_TYPE, BEARER)));
        }
    }

    private void mcp(HttpExchange request) throws IOException {
        try (request) {
            if (!(PREFIX + TOKEN).equals(request.getRequestHeaders().getFirst(AUTHORIZATION))) {
                request.sendResponseHeaders(401, -1);
                return;
            }
            // 无状态端点无需 GET 通知流，initialized 通知按契约返回空 202。
            if (!POST.equals(request.getRequestMethod())) {
                request.sendResponseHeaders(405, -1);
                return;
            }
            JsonNode message = JSON.readTree(request.getRequestBody());
            messages.add(message);
            String method = message.path(METHOD).stringValue();
            if (INITIALIZED.equals(method)) {
                request.sendResponseHeaders(202, -1);
                return;
            }
            Object result = switch (method) {
                case INITIALIZE -> Map.of(PROTOCOL, message.path(PARAMS).path(PROTOCOL).stringValue(),
                        CAPABILITIES, Map.of(TOOLS_KEY, Map.of()), SERVER_INFO, Map.of(NAME, SERVER, VERSION, ONE));
                case TOOLS -> {
                    List<Map<String, Object>> tools = new ArrayList<>();
                    for (String tool : List.of(LIST, SOURCE)) {
                        tools.add(Map.of(NAME, tool, INPUT_SCHEMA, Map.of(TYPE, OBJECT), OUTPUT_SCHEMA, Map.of(TYPE, OBJECT)));
                    }
                    yield Map.of(TOOLS_KEY, tools);
                }
                case CALL -> toolError
                        ? Map.of(ERROR, true, CONTENT, List.of(Map.of(TYPE, TEXT, TEXT,
                                JSON.writeValueAsString(Map.of(CODE, DEPLOYMENT_CHANGED, MESSAGE, DIAGNOSTIC)))))
                        : Map.of(ERROR, false, STRUCTURED, output, CONTENT, List.of());
                default -> throw new IOException("未知测试 RPC 方法");
            };
            String reply = JSON.writeValueAsString(Map.of(RPC, V2, ID, message.get(ID), RESULT, result));
            if (CALL.equals(method)) send(request, SSE, SSE_MESSAGE + reply + END_EVENT);
            else send(request, JSON_TYPE, reply);
        }
    }

    private void send(HttpExchange request, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        request.getResponseHeaders().set(CONTENT_TYPE, contentType);
        request.sendResponseHeaders(200, bytes.length);
        request.getResponseBody().write(bytes);
    }
}
