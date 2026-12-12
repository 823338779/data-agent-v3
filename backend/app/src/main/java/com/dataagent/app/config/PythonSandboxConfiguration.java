package com.dataagent.app.config;

import com.dataagent.app.sandbox.SandboxFileStore;
import com.dataagent.app.sandbox.SandboxService;
import com.dataagent.sandbox.PythonJobRunner;
import com.dataagent.tool.sandbox.RunPythonTool;
import com.dataagent.model.sandbox.SandboxStorageProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;

import java.net.URI;
import java.time.Clock;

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

    @Bean
    SandboxFileStore sandboxFileStore(S3Client sandboxS3Client, SandboxStorageProperties storage) {
        return new SandboxFileStore(sandboxS3Client, storage);
    }

    @Bean
    RunPythonTool runPythonTool(PythonJobRunner runner, SandboxFileStore files) {
        return new RunPythonTool(new SandboxService(runner, files));
    }

    @Bean
    Clock sandboxClock() {
        return Clock.systemUTC();
    }
}
