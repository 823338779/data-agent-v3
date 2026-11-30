package com.datagent.assets;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.time.Instant;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** 从指标平台取得静态 Bearer 凭据的可信身份。 */
@Component
class MetricPlatformIdentityClient {
    private static final String ME = "/api/v1/auth/me", BEARER = "Bearer ";
    private static final String TYPE = "type", AGENT_ACCESS = "AGENT_ACCESS", ROLE = "role", READ_ONLY = "READ_ONLY";
    private static final String CREDENTIAL = "credential", EXPIRY = "expiresAt", ID = "id";
    private static final String TENANT = "tenant_id", IDENTITY = "identityId", SUBJECT = "subject", DISPLAY = "displayName";
    private static final Pattern TOKEN_FORMAT = Pattern.compile("mpat_[A-Za-z0-9_-]{43}");
    private static final Pattern TENANT_FORMAT = Pattern.compile("tn_[0-9]{5}");
    private static final int TIMEOUT_MS = 10_000, MAX_BODY = 16 * 1024;
    /** 固定的、由后端部署配置提供的平台地址。 */
    private final URI base;
    /** 平台响应的 JSON 编解码器。 */
    private final ObjectMapper json;

    MetricPlatformIdentityClient(@Value("${agent.platform.url:http://127.0.0.1:8090}") URI base, ObjectMapper json) {
        this.base = base;
        this.json = json;
    }

    record Identity(String tenantId, UUID identityId, String subject, String displayName,
                    UUID credentialId, Instant expiresAt) {}

    URI base() { return base; }

    Identity verify(String rawToken) {
        if (rawToken == null || !TOKEN_FORMAT.matcher(rawToken).matches()) throw invalid();
        HttpURLConnection connection = null;
        try {
            // 禁止携带凭据跟随重定向，读取固定大小的身份回执。
            connection = (HttpURLConnection) base.resolve(ME).toURL().openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(TIMEOUT_MS);
            connection.setReadTimeout(TIMEOUT_MS);
            connection.setRequestProperty(HttpHeaders.AUTHORIZATION, BEARER + rawToken);
            int status = connection.getResponseCode();
            if (status == 401 || status == 403) throw invalid();
            if (status != 200) throw PlatformBindingFailure.unavailable();
            try (InputStream body = connection.getInputStream()) {
                byte[] data = body.readNBytes(MAX_BODY + 1);
                if (data.length > MAX_BODY) throw PlatformBindingFailure.unavailable();
                return identity(json.readTree(data));
            }
        } catch (PlatformBindingFailure failure) {
            throw failure;
        } catch (IOException | RuntimeException failure) {
            throw PlatformBindingFailure.unavailable();
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static Identity identity(JsonNode response) {
        JsonNode credential = response.path(CREDENTIAL);
        String tenant = response.path(TENANT).asString("");
        String subject = response.path(SUBJECT).asString("");
        if (!AGENT_ACCESS.equals(credential.path(TYPE).asString(""))
                || !READ_ONLY.equals(response.path(ROLE).asString(""))) throw invalid();
        if (!TENANT_FORMAT.matcher(tenant).matches() || subject.isBlank()) throw PlatformBindingFailure.unavailable();
        JsonNode expiry = credential.path(EXPIRY);
        return new Identity(tenant, UUID.fromString(response.path(IDENTITY).asString()), subject,
                response.path(DISPLAY).asString(subject), UUID.fromString(credential.path(ID).asString()),
                expiry.isNull() || expiry.isMissingNode() ? null : Instant.parse(expiry.asString()));
    }

    private static PlatformBindingFailure invalid() {
        return new PlatformBindingFailure(HttpStatus.UNPROCESSABLE_CONTENT,
                PlatformBindingFailure.INVALID, "请输入指标平台签发的有效只读 Agent 令牌");
    }
}
