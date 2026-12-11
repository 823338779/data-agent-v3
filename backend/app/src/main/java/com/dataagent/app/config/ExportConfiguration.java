package com.dataagent.app.config;

import com.dataagent.app.account.AccountService;
import com.dataagent.app.export.ExportExpirationCleaner;
import com.dataagent.app.export.ExportJobOrchestrator;
import com.dataagent.model.config.ExportStorageProperties;
import com.dataagent.app.export.S3ExportObjectStore;
import com.dataagent.sandbox.SandboxJobRunner;
import com.dataagent.persistence.service.ExportJobPersistenceService;
import com.dataagent.tool.export.DataExporter;
import com.dataagent.tool.export.ExportExcelTool;
import com.dataagent.tool.export.ExportJobCreator;
import com.dataagent.tool.export.ExportObjectStore;
import com.dataagent.tool.export.MetricPlatformStreamingDataExporter;
import com.dataagent.tool.git.GiteaClient;
import com.dataagent.tool.metric.DeployedQueryClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.io.IOException;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.UUID;

/** Excel 异步导出业务装配，按 app.export.enabled=true 启用。 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@EnableConfigurationProperties(ExportStorageProperties.class)
@ConditionalOnProperty(prefix = "app.export", name = "enabled", havingValue = "true")
public class ExportConfiguration {

    @Bean
    TaskScheduler exportTaskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(4);
        scheduler.setThreadNamePrefix("export-orchestrator-");
        return scheduler;
    }

    @Bean(destroyMethod = "close")
    S3Client exportS3Client(ExportStorageProperties properties) {
        return S3Client.builder()
                .endpointOverride(URI.create(properties.getEndpoint()))
                .region(Region.of(properties.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(properties.getAccessKey(), properties.getSecretKey())))
                .serviceConfiguration(S3Configuration.builder()
                        .pathStyleAccessEnabled(properties.isPathStyleAccess())
                        .build())
                .build();
    }

    @Bean(destroyMethod = "close")
    S3Presigner exportS3Presigner(ExportStorageProperties properties) {
        return S3Presigner.builder()
                .endpointOverride(URI.create(properties.getEndpoint()))
                .region(Region.of(properties.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(properties.getAccessKey(), properties.getSecretKey())))
                .serviceConfiguration(S3Configuration.builder()
                        .pathStyleAccessEnabled(properties.isPathStyleAccess())
                        .build())
                .build();
    }

    @Bean
    ExportObjectStore exportObjectStore(S3Client exportS3Client, S3Presigner exportS3Presigner,
            ExportStorageProperties properties) {
        return new S3ExportObjectStore(exportS3Client, exportS3Presigner, properties);
    }

    @Bean
    DeployedQueryClient exportDeployedQueryClient(@Value("${app.metric-platform.url:http://127.0.0.1:8090}") String platformUrl) {
        return new DeployedQueryClient(platformUrl);
    }

    @Bean
    DataExporter dataExporter(DeployedQueryClient exportDeployedQueryClient, ExportObjectStore exportObjectStore) {
        return new MetricPlatformStreamingDataExporter(
                exportDeployedQueryClient, exportObjectStore, 100L * 1024L * 1024L, Duration.ofMinutes(30));
    }

    @Bean
    ExportExcelTool exportExcelTool(DeployedQueryClient exportDeployedQueryClient, AccountService accountService,
            GiteaClient giteaClient, ExportJobPersistenceService persistenceService) throws IOException {
        ExportJobCreator creator = request -> persistenceService.createPending(
                request.userId(),
                request.sessionId(),
                request.toolCallId(),
                request.sourceType(),
                request.environmentId(),
                request.buildId(),
                request.fetchMode(),
                request.queryPayloadJson(),
                request.fileName(),
                request.formatScript()).getId();
        return new ExportExcelTool(exportDeployedQueryClient, accountService::platformToken, giteaClient, creator);
    }

    @Bean
    ExportJobOrchestrator exportJobOrchestrator(ExportJobPersistenceService persistenceService,
            ExportObjectStore exportObjectStore, DataExporter dataExporter, SandboxJobRunner sandboxJobRunner,
            AccountService accountService, ExportStorageProperties storageProperties) {
        String instanceId = "agent-" + UUID.randomUUID().toString().substring(0, 8);
        return new ExportJobOrchestrator(
                persistenceService,
                exportObjectStore,
                dataExporter,
                sandboxJobRunner,
                accountService::platformToken,
                Duration.ofDays(storageProperties.getRetentionDays()),
                Clock.systemUTC(),
                instanceId);
    }

    @Bean
    ExportExpirationCleaner exportExpirationCleaner(ExportJobPersistenceService persistenceService,
            ExportObjectStore exportObjectStore) {
        return new ExportExpirationCleaner(persistenceService, exportObjectStore, Clock.systemUTC());
    }
}
