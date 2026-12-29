package com.dataagent.app.security;

import com.dataagent.app.AgentApplication;
import com.dataagent.model.account.AccountProfileResponse;
import com.dataagent.model.account.CsrfResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.testcontainers.containers.GenericContainer;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfSystemProperty(named = "session.redis.tests", matches = "true")
class RedisSessionIntegrationTest {
    private final HttpClient client = HttpClient.newHttpClient();
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void loginSurvivesRestartUntilLogoutRevokesTheOriginalCookie() throws Exception {
        String password = UUID.randomUUID().toString();
        try (GenericContainer<?> postgres = new GenericContainer<>("postgres:17-alpine")
                .withEnv("POSTGRES_PASSWORD", password).withExposedPorts(5432);
             GenericContainer<?> redis = new GenericContainer<>("redis:7.4-alpine")
                     .withEnv("REDISCLI_AUTH", password)
                     .withCommand("redis-server", "--requirepass", password).withExposedPorts(6379)) {
            postgres.start();
            redis.start();
            String[] settings = {
                    "--server.port=0", "--spring.devtools.add-properties=false",
                    "--spring.main.banner-mode=off", "--logging.level.root=WARN", "--app.rag.enabled=false",
                    "--spring.datasource.url=jdbc:postgresql://" + postgres.getHost() + ":" + postgres.getMappedPort(5432) + "/postgres",
                    "--spring.datasource.username=postgres", "--spring.datasource.password=" + password,
                    "--spring.flyway.placeholders.bootstrapAdminPasswordHash=" + new BCryptPasswordEncoder(4).encode(password),
                    "--spring.data.redis.host=" + redis.getHost(), "--spring.data.redis.port=" + redis.getMappedPort(6379),
                    "--spring.data.redis.password=" + password
            };

            String cookie;
            CsrfResponse csrf;
            AccountProfileResponse account;
            try (ConfigurableApplicationContext first = SpringApplication.run(AgentApplication.class, settings)) {
                URI auth = authUrl(first);
                HttpResponse<String> initial = client.send(HttpRequest.newBuilder(auth.resolve("csrf")).build(),
                        HttpResponse.BodyHandlers.ofString());
                HttpResponse<String> login = post(auth.resolve("login"), sessionCookie(initial),
                        json.readValue(initial.body(), CsrfResponse.class), "username=admin&password=" + password);
                assertEquals(200, login.statusCode());
                cookie = sessionCookie(login);
                account = json.readValue(login.body(), AccountProfileResponse.class);
                assertEquals(account, currentAccount(auth, cookie));
                csrf = json.readValue(get(auth.resolve("csrf"), cookie).body(), CsrfResponse.class);
            }

            String sessionKey = redis.execInContainer("redis-cli", "--scan", "--pattern", "agent:session:*")
                    .getStdout().strip();
            long secondsLeft = Long.parseLong(redis.execInContainer("redis-cli", "TTL", sessionKey).getStdout().strip());
            assertTrue(secondsLeft > 1740 && secondsLeft <= 1800, "登录会话的空闲超时应为 30 分钟");

            try (ConfigurableApplicationContext restarted = SpringApplication.run(AgentApplication.class, settings)) {
                URI auth = authUrl(restarted);
                assertEquals(account, currentAccount(auth, cookie));
                HttpResponse<String> logout = post(auth.resolve("logout"), cookie, csrf, "");
                assertEquals(204, logout.statusCode());
                assertTrue(logout.headers().allValues("Set-Cookie").stream()
                        .anyMatch(header -> header.startsWith("JSESSIONID=") && header.contains("Max-Age=0")));
                assertEquals(401, get(auth.resolve("me"), cookie).statusCode());
                assertEquals("0", redis.execInContainer("redis-cli", "EXISTS", sessionKey).getStdout().strip());
            }
        }
    }

    private URI authUrl(ConfigurableApplicationContext context) {
        return URI.create("http://127.0.0.1:" + context.getEnvironment().getRequiredProperty("local.server.port") + "/api/auth/");
    }

    private String sessionCookie(HttpResponse<String> response) {
        return response.headers().allValues("Set-Cookie").stream()
                .filter(header -> header.startsWith("JSESSIONID="))
                .map(header -> header.split(";", 2)[0]).findFirst().orElseThrow();
    }

    private AccountProfileResponse currentAccount(URI auth, String cookie) throws Exception {
        HttpResponse<String> response = get(auth.resolve("me"), cookie);
        assertEquals(200, response.statusCode());
        return json.readValue(response.body(), AccountProfileResponse.class);
    }

    private HttpResponse<String> get(URI uri, String cookie) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(uri).header("Cookie", cookie).build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(URI uri, String cookie, CsrfResponse csrf, String form) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(uri).header("Cookie", cookie)
                .header(csrf.headerName(), csrf.token()).header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form)).build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
