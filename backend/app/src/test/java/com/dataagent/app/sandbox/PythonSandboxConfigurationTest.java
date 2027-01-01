package com.dataagent.app.sandbox;

import com.dataagent.app.api.SandboxFileController;
import com.dataagent.app.config.PythonSandboxConfiguration;
import com.dataagent.sandbox.DockerEngineClient;
import com.dataagent.sandbox.SandboxConfiguration;
import com.dataagent.sandbox.WorkspaceMountClient;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.sts.StsClient;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class PythonSandboxConfigurationTest {
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void sandboxSwitchControlsToolAndDownloads(boolean enabled, @TempDir Path directory) throws Exception {
        Path certificates = directory.resolve("test.p12");
        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(null, "test-password".toCharArray());
        try (OutputStream target = Files.newOutputStream(certificates)) {
            store.store(target, "test-password".toCharArray());
        }
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            java.util.LinkedHashMap<String, Object> props = new java.util.LinkedHashMap<>();
            props.put("app.sandbox.enabled", String.valueOf(enabled));
            props.put("app.sandbox.docker.key-store", certificates.toString());
            props.put("app.sandbox.docker.key-store-password", "test-password");
            props.put("app.sandbox.docker.trust-store", certificates.toString());
            props.put("app.sandbox.docker.trust-store-password", "test-password");
            props.put("app.sandbox.mount.enabled", "true");
            props.put("app.sandbox.mount.key-store", certificates.toString());
            props.put("app.sandbox.mount.key-store-password", "test-password");
            props.put("app.sandbox.mount.trust-store", certificates.toString());
            props.put("app.sandbox.mount.trust-store-password", "test-password");
            props.put("app.sandbox.storage.sts-access-key", "sts-user");
            props.put("app.sandbox.storage.sts-secret-key", "sts-secret");
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", props));
            context.register(PythonSandboxConfiguration.class, SandboxConfiguration.class, SandboxFileController.class);
            context.scan("com.dataagent.sandbox", "com.dataagent.app.sandbox", "com.dataagent.tool.sandbox");
            context.refresh();
            List<String> names = context.getBeansOfType(ToolCallback.class).values().stream()
                    .map(tool -> tool.getToolDefinition().name()).toList();
            assertFalse(names.contains("export_excel"));
            assertEquals(enabled ? List.of("run_python") : List.of(), names);
            for (Class<?> bean : List.of(SandboxFileController.class, DockerEngineClient.class,
                    WorkspaceMountClient.class, S3Client.class, StsClient.class,
                    SandboxCredentialIssuer.class, SandboxWorkspaceCleaner.class)) {
                assertEquals(enabled ? 1 : 0, context.getBeansOfType(bean).size());
            }
        }
    }
}
