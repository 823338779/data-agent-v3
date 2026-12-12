package com.dataagent.sandbox;

import com.dataagent.model.sandbox.SandboxK8sProperties;
import com.dataagent.model.sandbox.SandboxStorageProperties;
import io.fabric8.kubernetes.client.KubernetesClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SandboxConfigurationTest {

    @Test
    void disabledSandboxDoesNotCreateSandboxClient(@TempDir Path directory) {
        for (Map<String, Object> properties : java.util.List.<Map<String, Object>>of(
                Map.of("app.sandbox.k8s.kubeconfig", directory.resolve("missing.yaml").toString()),
                Map.of("app.sandbox.enabled", "false",
                        "app.sandbox.k8s.kubeconfig", directory.resolve("missing.yaml").toString()))) {
            try (AnnotationConfigApplicationContext context = context(properties)) {
                assertTrue(context.getBeansOfType(KubernetesClient.class).isEmpty());
                assertTrue(context.getBeansOfType(PythonJobRunner.class).isEmpty());
            }
        }
    }

    @Test
    void enabledSandboxBindsPropertiesAndCreatesRunner(@TempDir Path directory) throws Exception {
        Path kubeconfig = directory.resolve("config.yaml");
        Files.writeString(kubeconfig, """
                apiVersion: v1
                kind: Config
                clusters:
                  - name: sandbox-test
                    cluster:
                      server: http://127.0.0.1:18080
                contexts:
                  - name: sandbox-test
                    context:
                      cluster: sandbox-test
                current-context: sandbox-test
                """);
        try (AnnotationConfigApplicationContext context = context(Map.of(
                "app.sandbox.enabled", "true",
                "app.sandbox.k8s.kubeconfig", kubeconfig.toString(),
                "app.sandbox.k8s.namespace", "sandbox-test",
                "app.sandbox.storage.bucket", "sandbox-exports"))) {
            assertEquals(1, context.getBeansOfType(KubernetesClient.class).size());
            assertEquals("http://127.0.0.1:18080/",
                    context.getBean(KubernetesClient.class).getMasterUrl().toString());
            assertEquals("sandbox-test", context.getBean(SandboxK8sProperties.class).getNamespace());
            assertEquals("sandbox-exports", context.getBean(SandboxStorageProperties.class).getBucket());
            assertInstanceOf(KubernetesPythonJobRunner.class, context.getBean(PythonJobRunner.class));
        }
    }

    private static AnnotationConfigApplicationContext context(Map<String, Object> properties) {
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", properties));
        context.scan("com.dataagent.sandbox");
        context.refresh();
        return context;
    }
}
