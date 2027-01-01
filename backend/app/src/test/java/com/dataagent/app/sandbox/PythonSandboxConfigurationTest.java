package com.dataagent.app.sandbox;

import com.dataagent.app.api.SandboxFileController;
import com.dataagent.app.config.PythonSandboxConfiguration;
import com.dataagent.sandbox.DockerEngineClient;
import com.dataagent.sandbox.SandboxConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.sts.StsClient;

import java.util.LinkedHashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class PythonSandboxConfigurationTest {
    @Test
    void sandboxToolAndBeansAreAlwaysEnabled() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            LinkedHashMap<String, Object> props = new LinkedHashMap<>();
            props.put("app.sandbox.docker.host", "http://127.0.0.1:2375");
            props.put("app.sandbox.storage.sts-access-key", "sts-user");
            props.put("app.sandbox.storage.sts-secret-key", "sts-secret");
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", props));
            context.register(PythonSandboxConfiguration.class, SandboxConfiguration.class, SandboxFileController.class);
            context.scan("com.dataagent.sandbox", "com.dataagent.app.sandbox", "com.dataagent.tool.sandbox");
            context.refresh();
            List<String> names = context.getBeansOfType(ToolCallback.class).values().stream()
                    .map(tool -> tool.getToolDefinition().name()).toList();
            assertFalse(names.contains("export_excel"));
            assertEquals(List.of("run_python"), names);
            for (Class<?> bean : List.of(SandboxFileController.class, DockerEngineClient.class,
                    S3Client.class, StsClient.class,
                    SandboxCredentialIssuer.class, SandboxWorkspaceCleaner.class)) {
                assertEquals(1, context.getBeansOfType(bean).size());
            }
        }
    }
}
