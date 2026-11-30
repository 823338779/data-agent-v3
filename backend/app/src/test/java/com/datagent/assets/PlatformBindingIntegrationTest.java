package com.datagent.assets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.verify;

import com.datagent.agent.AgentDefinition;
import com.datagent.persistence.PlatformBindingStore;
import com.datagent.session.PostgresTest;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest
class PlatformBindingIntegrationTest extends PostgresTest {
    private static final UUID IDENTITY = UUID.randomUUID(), OTHER = UUID.randomUUID(), CREDENTIAL = UUID.randomUUID();
    private static final String FIRST = "mpat_" + "a".repeat(43), NEXT = "mpat_" + "b".repeat(43);
    private static final String WRONG = "mpat_" + "c".repeat(43), LOGIN = "mpat_" + "d".repeat(43);
    private static final String REDIRECT = "mpat_" + "e".repeat(43);
    private static final AtomicInteger REDIRECT_REQUESTS = new AtomicInteger();
    private static HttpServer platform;

    @Autowired PlatformBindingService bindings;
    @Autowired PlatformBindingStore store;

    @DynamicPropertySource
    static void platform(DynamicPropertyRegistry registry) throws IOException {
        platform = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        platform.createContext("/api/v1/auth/me", PlatformBindingIntegrationTest::identity);
        platform.createContext("/redirect", exchange -> {
            try (exchange) {
                REDIRECT_REQUESTS.incrementAndGet();
                exchange.sendResponseHeaders(401, -1);
            }
        });
        platform.start();
        registry.add("agent.platform.url", () -> "http://127.0.0.1:" + platform.getAddress().getPort());
        registry.add("agent.platform.token.encryption.key", () -> java.util.Base64.getEncoder().encodeToString(new byte[32]));
        registry.add("agent.platform.expected.tenant.id", () -> "tn_00001");
        registry.add("agent.platform.expected.identity.id", IDENTITY::toString);
    }

    @AfterAll static void stop() { if (platform != null) platform.stop(0); }

    @Test void disconnectCannotTargetVersionThatWasMissingAtTheRead() {
        PlatformBindingStore empty = mock(PlatformBindingStore.class);
        PlatformBindingService service = new PlatformBindingService(empty, mock(MetricPlatformIdentityClient.class),
                mock(PlatformCredentialCipher.class), mock(AgentDefinition.class), Clock.systemUTC(), "", "");
        assertThatThrownBy(() -> service.disconnect(1)).isInstanceOfSatisfying(PlatformBindingFailure.class,
                failure -> assertThat(failure.code()).isEqualTo(PlatformBindingFailure.CONFLICT));
        verify(empty).find(PlatformBindingService.ACCOUNT);
        verifyNoMoreInteractions(empty);
    }

    @Test void encryptsCredentialAndPreservesIdentityAcrossRotationAndDisconnection() throws Exception {
        assertThat(bindings.status().state()).isEqualTo(PlatformBindingService.State.UNBOUND);
        assertThatThrownBy(() -> bindings.bind(WRONG, 0)).isInstanceOfSatisfying(PlatformBindingFailure.class,
                failure -> assertThat(failure.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
        assertThatThrownBy(() -> bindings.bind(LOGIN, 0)).isInstanceOfSatisfying(PlatformBindingFailure.class,
                failure -> assertThat(failure.code()).isEqualTo(PlatformBindingFailure.INVALID));
        assertThatThrownBy(() -> bindings.bind(REDIRECT, 0)).isInstanceOfSatisfying(PlatformBindingFailure.class,
                failure -> assertThat(failure.code()).isEqualTo(PlatformBindingFailure.UNAVAILABLE));
        assertThat(REDIRECT_REQUESTS).hasValue(0);

        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService attempts = Executors.newFixedThreadPool(2)) {
            Future<Long> left = attempts.submit(() -> firstBinding(start));
            Future<Long> right = attempts.submit(() -> firstBinding(start));
            start.countDown();
            assertThat(java.util.List.of(left.get(10, TimeUnit.SECONDS), right.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(1L, -1L);
        }
        assertThat(store.find(PlatformBindingService.ACCOUNT).encryptedToken()).doesNotContain(FIRST);
        assertThat(bindings.credential()).isEqualTo(FIRST);
        assertThat(bindings.status().state()).isEqualTo(PlatformBindingService.State.CONNECTED);
        assertThat(bindings.bind(NEXT, 1).version()).isEqualTo(2);
        assertThatThrownBy(() -> bindings.bind(FIRST, 1)).isInstanceOf(PlatformBindingFailure.class);
        assertThat(bindings.credential()).isEqualTo(NEXT);
        assertThat(bindings.disconnect(2).identityId()).isEqualTo(IDENTITY);
        assertThatThrownBy(bindings::credential).isInstanceOf(PlatformBindingFailure.class);
        assertThatThrownBy(() -> bindings.bind(WRONG, 3)).isInstanceOf(PlatformBindingFailure.class);
        assertThat(bindings.bind(FIRST, 3).version()).isEqualTo(4);
    }

    private long firstBinding(CountDownLatch start) throws InterruptedException {
        start.await();
        try {
            return bindings.bind(FIRST, 0).version();
        } catch (PlatformBindingFailure failure) {
            assertThat(failure.code()).isEqualTo(PlatformBindingFailure.CONFLICT);
            return -1;
        }
    }

    private static void identity(HttpExchange exchange) throws IOException {
        try (exchange) {
            String authorization = exchange.getRequestHeaders().getFirst("Authorization");
            if (("Bearer " + REDIRECT).equals(authorization)) {
                exchange.getResponseHeaders().set("Location", "/redirect");
                exchange.sendResponseHeaders(302, -1);
                return;
            }
            UUID identity = ("Bearer " + WRONG).equals(authorization) ? OTHER : IDENTITY;
            String role = ("Bearer " + LOGIN).equals(authorization) ? "TENANT_MANAGER" : "READ_ONLY";
            byte[] body = ("""
                    {"tenant_id":"tn_00001","identityId":"%s","subject":"reader","displayName":"Reader",
                     "role":"%s","credential":{"id":"%s","type":"AGENT_ACCESS","expiresAt":null}}
                    """).formatted(identity, role, CREDENTIAL).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        }
    }
}
