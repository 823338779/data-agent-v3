package com.dataagent.app.config;

import com.dataagent.model.sandbox.SandboxStorageProperties;
import java.net.URI;
import java.time.Clock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.sts.StsClient;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "app.sandbox", name = "enabled", havingValue = "true")
public class PythonSandboxConfiguration {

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
}
