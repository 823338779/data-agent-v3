package com.dataagent.sandbox;

import com.dataagent.model.sandbox.SandboxDockerProperties;
import com.dataagent.model.sandbox.SandboxStorageProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.sts.StsClient;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Clock;
import java.time.Duration;

/** Docker Engine、MinIO S3/STS 与时钟客户端装配。 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({SandboxStorageProperties.class, SandboxDockerProperties.class})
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

    @Bean(destroyMethod = "close")
    S3Client sandboxS3Client(SandboxStorageProperties storage) {
        return S3Client.builder().endpointOverride(URI.create(storage.getEndpoint()))
                .region(Region.of(storage.getRegion())).forcePathStyle(storage.isPathStyleAccess())
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(storage.getAccessKey(), storage.getSecretKey())))
                .build();
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnExpression("!'${app.sandbox.storage.sts-access-key:}'.isBlank() && !'${app.sandbox.storage.sts-secret-key:}'.isBlank()")
    StsClient sandboxStsClient(SandboxStorageProperties storage) {
        String endpoint = storage.getStsEndpoint() == null || storage.getStsEndpoint().isBlank()
                ? storage.getEndpoint() : storage.getStsEndpoint();
        return StsClient.builder().endpointOverride(URI.create(endpoint))
                .region(Region.of(storage.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(storage.getStsAccessKey(), storage.getStsSecretKey())))
                .build();
    }

    @Bean
    Clock sandboxClock() {
        return Clock.systemUTC();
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
