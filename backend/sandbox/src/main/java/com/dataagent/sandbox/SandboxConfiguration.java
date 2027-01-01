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
        HttpClient.Builder builder = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(properties.getRequestTimeoutSeconds()));
        if ("https".equals(host.getScheme())) {
            SSLContext tls = mutualTls(properties.getKeyStore(), properties.getKeyStorePassword(),
                    properties.getTrustStore(), properties.getTrustStorePassword());
            builder.sslContext(tls);
        } else if (!"http".equals(host.getScheme())) {
            throw new IllegalArgumentException("Docker Engine 地址仅支持 http 或 https");
        }
        return new DockerEngineClient(builder.build(), host, properties);
    }

    @Bean
    @ConditionalOnProperty(prefix = "app.sandbox.mount", name = "enabled", havingValue = "true")
    WorkspaceMountClient sandboxWorkspaceMountClient(SandboxMountProperties properties) throws Exception {
        URI endpoint = URI.create(properties.getEndpoint());
        if (!"https".equals(endpoint.getScheme())) {
            throw new IllegalArgumentException("工作区挂载服务必须使用 HTTPS 双向 TLS");
        }
        SSLContext tls = mutualTls(properties.getKeyStore(), properties.getKeyStorePassword(),
                properties.getTrustStore(), properties.getTrustStorePassword());
        HttpClient http = HttpClient.newBuilder().sslContext(tls)
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(properties.getRequestTimeoutSeconds())).build();
        return new WorkspaceMountClient(http, endpoint, properties);
    }

    private SSLContext mutualTls(String keyStorePath, String keyStorePassword,
            String trustStorePath, String trustStorePassword) throws Exception {
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store(keyStorePath, keyStorePassword), keyStorePassword.toCharArray());
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(store(trustStorePath, trustStorePassword));
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(keys.getKeyManagers(), trust.getTrustManagers(), null);
        return tls;
    }

    private KeyStore store(String path, String password) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream source = Files.newInputStream(Path.of(path))) {
            store.load(source, password.toCharArray());
        }
        return store;
    }
}
