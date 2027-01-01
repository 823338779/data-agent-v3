package com.dataagent.sandbox;

import com.dataagent.model.sandbox.SandboxDockerProperties;
import com.dataagent.model.sandbox.SandboxMountProperties;
import com.dataagent.model.sandbox.SandboxStorageProperties;
import com.sun.net.httpserver.HttpsServer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class SandboxConfigurationTest {
    @TempDir
    private static Path directory;
    private static Path identity;
    private static Path emptyTrust;
    private static SSLContext serverTls;

    @BeforeAll
    static void createTestIdentity() throws Exception {
        identity = directory.resolve("identity.p12");
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        Process process = new ProcessBuilder(keytool, "-genkeypair", "-alias", "test", "-keyalg", "RSA",
                "-keysize", "2048", "-storetype", "PKCS12", "-keystore", identity.toString(),
                "-storepass", "test-password", "-dname", "CN=localhost", "-validity", "1",
                "-ext", "SAN=dns:localhost", "-ext", "EKU=serverAuth,clientAuth")
                .redirectErrorStream(true).start();
        assertTrue(process.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, process.exitValue());
        KeyStore keys = KeyStore.getInstance("PKCS12");
        try (InputStream source = Files.newInputStream(identity)) {
            keys.load(source, "test-password".toCharArray());
        }
        KeyManagerFactory km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        km.init(keys, "test-password".toCharArray());
        TrustManagerFactory tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tm.init(keys);
        serverTls = SSLContext.getInstance("TLS");
        serverTls.init(km.getKeyManagers(), tm.getTrustManagers(), null);
        emptyTrust = directory.resolve("empty.p12");
        KeyStore empty = KeyStore.getInstance("PKCS12");
        empty.load(null, "test-password".toCharArray());
        try (OutputStream target = Files.newOutputStream(emptyTrust)) {
            empty.store(target, "test-password".toCharArray());
        }
    }

    @Test
    void disabledSandboxDoesNotReadCertificates() {
        for (Map<String, Object> properties : List.<Map<String, Object>>of(
                Map.of("app.sandbox.docker.key-store", "missing.p12"),
                Map.of("app.sandbox.enabled", "false", "app.sandbox.docker.key-store", "missing.p12"))) {
            try (AnnotationConfigApplicationContext context = context(properties)) {
                assertTrue(context.getBeansOfType(DockerEngineClient.class).isEmpty());
                assertTrue(context.getBeansOfType(PythonJobRunner.class).isEmpty());
            }
        }
    }

    @Test
    void enabledSandboxBindsPropertiesAndCreatesRunner() {
        try (AnnotationConfigApplicationContext context = context(properties("https://localhost:2376", identity))) {
            assertEquals(1, context.getBeansOfType(DockerEngineClient.class).size());
            assertEquals(1, context.getBeansOfType(WorkspaceMountClient.class).size());
            assertEquals("https://localhost:2376", context.getBean(SandboxDockerProperties.class).getHost());
            assertEquals("sandbox-exports", context.getBean(SandboxStorageProperties.class).getBucket());
            assertInstanceOf(DockerPythonJobRunner.class, context.getBean(PythonJobRunner.class));
        }
    }

    @Test
    void bindsMountAndStsProperties() {
        java.util.LinkedHashMap<String, Object> props = new java.util.LinkedHashMap<>(properties("https://localhost:2376", identity));
        props.put("app.sandbox.mount.endpoint", "https://mount.internal:8443");
        props.put("app.sandbox.mount.flush-timeout-seconds", "90");
        props.put("app.sandbox.storage.sts-access-key", "sts-user");
        props.put("app.sandbox.storage.sts-secret-key", "sts-secret");
        props.put("app.sandbox.storage.sts-duration-seconds", "4200");
        try (AnnotationConfigApplicationContext context = context(props)) {
            SandboxMountProperties mount = context.getBean(SandboxMountProperties.class);
            SandboxStorageProperties storage = context.getBean(SandboxStorageProperties.class);
            assertEquals("https://mount.internal:8443", mount.getEndpoint());
            assertEquals(90, mount.getFlushTimeoutSeconds());
            assertEquals("sts-user", storage.getStsAccessKey());
            assertEquals("sts-secret", storage.getStsSecretKey());
            assertEquals(4200L, storage.getStsDurationSeconds());
        }
    }

    @Test
    void allowsPlaintextHttpEngineAndRejectsUnsupportedScheme() {
        try (AnnotationConfigApplicationContext httpCtx = context(Map.of(
                "app.sandbox.enabled", "true",
                "app.sandbox.docker.host", "http://127.0.0.1:2375",
                "app.sandbox.storage.bucket", "sandbox-exports"))) {
            assertEquals(1, httpCtx.getBeansOfType(DockerEngineClient.class).size());
            assertTrue(httpCtx.getBeansOfType(WorkspaceMountClient.class).isEmpty());
        }
        assertThrows(org.springframework.beans.BeansException.class,
                () -> context(properties("ftp://localhost:2375", identity)));
    }

    @Test
    void authenticatesBothPeersAndRejectsUntrustedServerOrWrongHostname() throws Exception {
        HttpsServer server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setHttpsConfigurator(new SandboxTestHttpsConfigurator(serverTls));
        server.createContext("/", exchange -> {
            byte[] response = "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        String host = "https://localhost:" + server.getAddress().getPort();
        try (AnnotationConfigApplicationContext valid = context(properties(host, identity));
                AnnotationConfigApplicationContext invalid = context(properties(host, emptyTrust));
                AnnotationConfigApplicationContext wrongHost = context(properties(
                        "https://127.0.0.1:" + server.getAddress().getPort(), identity))) {
            valid.getBean(DockerEngineClient.class).command("GET", "/info", null, deadline());
            assertThrows(IllegalStateException.class,
                    () -> invalid.getBean(DockerEngineClient.class).command("GET", "/info", null, deadline()));
            assertThrows(IllegalStateException.class,
                    () -> wrongHost.getBean(DockerEngineClient.class).command("GET", "/info", null, deadline()));
            TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            KeyStore trusted = KeyStore.getInstance("PKCS12");
            try (InputStream source = Files.newInputStream(identity)) {
                trusted.load(source, "test-password".toCharArray());
            }
            trust.init(trusted);
            SSLContext noIdentity = SSLContext.getInstance("TLS");
            noIdentity.init(null, trust.getTrustManagers(), null);
            DockerEngineClient anonymous = new DockerEngineClient(HttpClient.newBuilder().sslContext(noIdentity).build(),
                    URI.create(host), new SandboxDockerProperties());
            assertThrows(IllegalStateException.class, () -> anonymous.command("GET", "/info", null, deadline()));
        } finally {
            server.stop(0);
        }
    }

    private long deadline() {
        return System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    }

    private Map<String, Object> properties(String host, Path trustStore) {
        java.util.LinkedHashMap<String, Object> map = new java.util.LinkedHashMap<>();
        map.put("app.sandbox.enabled", "true");
        map.put("app.sandbox.docker.host", host);
        map.put("app.sandbox.docker.key-store", identity.toString());
        map.put("app.sandbox.docker.key-store-password", "test-password");
        map.put("app.sandbox.docker.trust-store", trustStore.toString());
        map.put("app.sandbox.docker.trust-store-password", "test-password");
        map.put("app.sandbox.mount.enabled", "true");
        map.put("app.sandbox.mount.endpoint", "https://localhost:8443");
        map.put("app.sandbox.mount.key-store", identity.toString());
        map.put("app.sandbox.mount.key-store-password", "test-password");
        map.put("app.sandbox.mount.trust-store", trustStore.toString());
        map.put("app.sandbox.mount.trust-store-password", "test-password");
        map.put("app.sandbox.storage.bucket", "sandbox-exports");
        return map;
    }

    private static AnnotationConfigApplicationContext context(Map<String, Object> properties) {
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", properties));
        context.scan("com.dataagent.sandbox");
        context.refresh();
        return context;
    }
}
