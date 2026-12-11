package com.dataagent.app.export;

import com.dataagent.app.account.AccountService;
import com.dataagent.model.config.ExportStorageProperties;
import com.dataagent.persistence.service.ExportJobPersistenceService;
import com.dataagent.sandbox.SandboxJobRunner;
import com.dataagent.tool.export.DataExporter;
import com.dataagent.tool.export.ExportObjectStore;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import software.amazon.awssdk.auth.credentials.AnonymousCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.time.Clock;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ExportComponentInjectionTest {

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void componentScanHonorsExportSwitch(boolean enabled) {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test",
                    Map.of("app.export.enabled", Boolean.toString(enabled))));
            if (enabled) {
                context.registerBean(S3Client.class, () -> S3Client.builder().region(Region.US_EAST_1)
                        .credentialsProvider(AnonymousCredentialsProvider.create()).build());
                context.registerBean(S3Presigner.class, () -> S3Presigner.builder().region(Region.US_EAST_1)
                        .credentialsProvider(AnonymousCredentialsProvider.create()).build());
                context.registerBean(ExportStorageProperties.class, ExportStorageProperties::new);
                context.registerBean(ExportJobPersistenceService.class, () -> new ExportJobPersistenceService(null));
                context.registerBean(AccountService.class,
                        () -> new AccountService(null, null, null, null, null, null, null, null));
                context.registerBean(Clock.class, Clock::systemUTC);
                context.registerBean(DataExporter.class, () -> request -> {
                    throw new AssertionError("装配测试不应执行数据导出");
                });
                context.registerBean(SandboxJobRunner.class, () -> new SandboxJobRunner() {
                    @Override
                    public String submitFormatJob(UUID jobId, String rawPrefix, String scriptObjectKey, String outputPrefix) {
                        throw new AssertionError("装配测试不应提交沙箱任务");
                    }

                    @Override
                    public SandboxJobState inspectJob(String k8sJobName) {
                        throw new AssertionError("装配测试不应查询沙箱任务");
                    }
                });
            }
            context.scan("com.dataagent.app.export");
            context.refresh();
            int expectedCount = enabled ? 1 : 0;
            assertEquals(expectedCount, context.getBeansOfType(ExportObjectStore.class).size());
            assertEquals(expectedCount, context.getBeansOfType(ExportJobOrchestrator.class).size());
            assertEquals(expectedCount, context.getBeansOfType(ExportExpirationCleaner.class).size());
        }
    }
}
