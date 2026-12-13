package com.dataagent.app.knowledge;

import com.dataagent.model.knowledge.FeishuDocumentRef;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 只向飞书开放平台发送应用凭证，粘贴的链接仅用于识别文档。 */
@Component
@ConditionalOnProperty(prefix = "app.rag", name = "enabled", havingValue = "true", matchIfMissing = true)
public class FeishuDocumentClient {
    private static final Pattern LINK = Pattern.compile("/(docx|wiki)/([a-zA-Z0-9]+)/?");
    private static final String DOCUMENTS = "/open-apis/docx/v1/documents/";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final Duration timeout;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final String appId;
    private final String appSecret;
    private final URI tokenUrl;
    private final URI apiRoot;
    private final Clock clock;
    private String token;
    private Instant refreshAt = Instant.MIN;

    @Autowired
    public FeishuDocumentClient(@Value("${app.rag.feishu.app-id:}") String appId,
            @Value("${app.rag.feishu.app-secret:}") String appSecret) {
        this(appId, appSecret, URI.create("https://accounts.feishu.cn/oauth/v3/token"),
                URI.create("https://open.feishu.cn"), Clock.systemUTC(), Duration.ofSeconds(15));
    }

    FeishuDocumentClient(String appId, String appSecret, URI tokenUrl, URI apiRoot, Clock clock, Duration timeout) {
        this.timeout = timeout;
        this.appId = appId;
        this.appSecret = appSecret;
        this.tokenUrl = tokenUrl;
        this.apiRoot = apiRoot;
        this.clock = clock;
    }

    public boolean configured() {
        return !appId.isBlank() && !appSecret.isBlank();
    }

    public FeishuDocumentRef resolve(String url) {
        URI uri;
        try {
            uri = URI.create(url.strip());
        } catch (IllegalArgumentException invalidUrl) {
            throw invalidLink();
        }
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null
                || uri.getPort() != -1 && uri.getPort() != 443) {
            throw invalidLink();
        }
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        Matcher link = LINK.matcher(uri.getRawPath());
        if (!(host.equals("feishu.cn") || host.endsWith(".feishu.cn")) || !link.matches()) {
            throw invalidLink();
        }
        String id = link.group(2);
        if (link.group(1).equals("wiki")) {
            JsonNode node = get("/open-apis/wiki/v2/spaces/get_node?token=" + id).path("node");
            if (!"docx".equals(node.path("obj_type").asString(""))) {
                throw invalidLink();
            }
            id = node.path("obj_token").asString("");
            if (!id.matches("[a-zA-Z0-9]+")) {
                throw unavailable();
            }
        }
        return new FeishuDocumentRef("https://" + host + uri.getRawPath(), id);
    }

    public String readMarkdown(String documentId) {
        JsonNode content = get("/open-apis/docs/v1/content?doc_token=" + documentId
                + "&doc_type=docx&content_type=markdown").path("content");
        if (!content.isString()) {
            throw unavailable();
        }
        String markdown = content.asString();
        if (markdown.length() > 200000) {
            throw new FeishuReadException("FEISHU_TOO_LONG", "飞书文档正文不能超过 200000 个字符。");
        }
        return markdown;
    }

    public String readTitle(String documentId) {
        String title = get(DOCUMENTS + documentId).path("document").path("title").asString("").strip();
        if (title.isEmpty()) {
            return "未命名飞书文档";
        }
        return title.codePointCount(0, title.length()) > 200 ? title.substring(0, title.offsetByCodePoints(0, 200)) : title;
    }

    private JsonNode get(String path) {
        String current = accessToken(null);
        JsonNode result = request(path, current);
        int code = result.path("code").asInt(-1);
        if (code == 99991663 || code == 99991665) {
            result = request(path, accessToken(current));
        }
        return switch (result.path("code").asInt(-1)) {
            case 0 -> result.path("data");
            case 99991672, 99991676, 91403, 131006, 1770032, 2889902 -> throw forbidden();
            case 131002, 1770001, 2889904 -> throw invalidLink();
            case 1770002, 1770003, 131005, 91402, 2889906, 2889914 -> throw missing();
            case 1770033, 2889925 -> throw new FeishuReadException("FEISHU_TOO_LONG", "正文超过飞书接口的长度限制。");
            default -> throw unavailable();
        };
    }

    private JsonNode request(String path, String credential) {
        return send(HttpRequest.newBuilder(apiRoot.resolve(path))
                .header("Authorization", "Bearer " + credential).GET().build());
    }

    private synchronized String accessToken(String rejected) {
        if (!configured()) {
            throw new FeishuReadException("FEISHU_NOT_CONFIGURED", "服务端未配置飞书应用，请联系管理员。");
        }
        if (clock.instant().isBefore(refreshAt) && !token.equals(rejected)) {
            return token;
        }
        String form = "grant_type=client_credentials&client_id=" + URLEncoder.encode(appId, StandardCharsets.UTF_8)
                + "&client_secret=" + URLEncoder.encode(appSecret, StandardCharsets.UTF_8);
        JsonNode response = send(HttpRequest.newBuilder(tokenUrl)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form)).build());
        String granted = response.path("access_token").asString("");
        int seconds = response.path("expires_in").asInt();
        if (granted.isBlank() || seconds <= 0) {
            throw new FeishuReadException("FEISHU_AUTH_FAILED", "获取飞书应用凭证失败，请检查应用配置。");
        }
        token = granted;
        refreshAt = clock.instant().plusSeconds(seconds - 60L);
        return token;
    }

    private JsonNode send(HttpRequest request) {
        // JDK 17 的请求超时在收到响应头后结束，这里限制包含读取整个正文的总耗时。
        CompletableFuture<HttpResponse<String>> pending =
                http.sendAsync(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        try {
            HttpResponse<String> response = pending.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            int status = response.statusCode();
            if (status == 404) throw missing();
            if (status == 429) throw new FeishuReadException("FEISHU_RATE_LIMIT", "飞书请求过于频繁，请稍后重试。");
            if (status != 200 && status != 400 && status != 401 && status != 403 && status != 500) throw unavailable();
            JsonNode data;
            try {
                data = JSON.readTree(response.body());
            } catch (JacksonException invalidBody) {
                if (status == 403) throw forbidden();
                throw unavailable();
            }
            int code = data.path("code").asInt();
            // 云文档接口用 403 表示文档已删除，用 500 表示正文过长。
            if (status == 403 && code != 2889906) throw forbidden();
            if (status != 200 && code == 0) throw unavailable();
            return data;
        } catch (TimeoutException expired) {
            pending.cancel(true);
            throw unavailable();
        } catch (InterruptedException interrupted) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (ExecutionException failure) {
            throw unavailable();
        }
    }

    private static FeishuReadException invalidLink() {
        return new FeishuReadException("FEISHU_INVALID_LINK", "请使用飞书新版文档或指向新版文档的知识库链接。");
    }

    private static FeishuReadException forbidden() {
        return new FeishuReadException("FEISHU_FORBIDDEN", "飞书应用无权读取该文档，请为应用授权。");
    }

    private static FeishuReadException missing() {
        return new FeishuReadException("FEISHU_DOCUMENT_MISSING", "飞书文档不存在或已被删除。");
    }

    private static FeishuReadException unavailable() {
        return new FeishuReadException("FEISHU_UNAVAILABLE", "无法读取飞书文档，请稍后重试。");
    }
}
