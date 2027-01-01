package com.dataagent.sandbox;

import com.dataagent.model.sandbox.SandboxDockerProperties;
import com.dataagent.model.sandbox.SandboxMountProperties;
import com.dataagent.model.sandbox.SandboxStorageProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;

/** 远程 Docker Engine 客户端装配，使用双向 TLS。 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({SandboxStorageProperties.class, SandboxDockerProperties.class, SandboxMountProperties.class})
@ConditionalOnProperty(prefix = "app.sandbox", name = "enabled", havingValue = "true")
public class SandboxConfiguration {

    @Bean
    DockerEngineClient sandboxDockerClient(SandboxDockerProperties properties) throws Exception {
        URI host = URI.create(properties.getHost());
        if (!"https".equals(host.getScheme())) {
            throw new IllegalArgumentException("远程 Docker Engine 必须使用 HTTPS 双向 TLS");
        }
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store(properties.getKeyStore(), properties.getKeyStorePassword()),
                properties.getKeyStorePassword().toCharArray());
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(store(properties.getTrustStore(), properties.getTrustStorePassword()));
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(keys.getKeyManagers(), trust.getTrustManagers(), null);
        HttpClient http = HttpClient.newBuilder().sslContext(tls)
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(properties.getRequestTimeoutSeconds())).build();
        return new DockerEngineClient(http, host, properties);
    }

    private KeyStore store(String path, String password) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream source = Files.newInputStream(Path.of(path))) {
            store.load(source, password.toCharArray());
        }
        return store;
    }
}
