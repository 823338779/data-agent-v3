package com.dataagent.app.sandbox;

import com.dataagent.app.api.SandboxFileController;
import com.dataagent.app.config.PythonSandboxConfiguration;
import com.dataagent.sandbox.SandboxConfiguration;
import io.fabric8.kubernetes.client.KubernetesClient;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import software.amazon.awssdk.services.s3.S3Client;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class PythonSandboxConfigurationTest {
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void sandboxSwitchControlsToolAndDownloads(boolean enabled) {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test",
                    Map.of("app.sandbox.enabled", String.valueOf(enabled))));
            context.register(PythonSandboxConfiguration.class, SandboxConfiguration.class, SandboxFileController.class);
            context.scan("com.dataagent.sandbox", "com.dataagent.app.sandbox", "com.dataagent.tool.sandbox");
            context.refresh();
            List<String> names = context.getBeansOfType(ToolCallback.class).values().stream()
                    .map(tool -> tool.getToolDefinition().name()).toList();
            assertFalse(names.contains("export_excel"));
            assertEquals(enabled ? List.of("run_python") : List.of(), names);
            for (Class<?> bean : List.of(SandboxFileController.class, KubernetesClient.class, S3Client.class)) {
                assertEquals(enabled ? 1 : 0, context.getBeansOfType(bean).size());
            }
        }
    }
}
