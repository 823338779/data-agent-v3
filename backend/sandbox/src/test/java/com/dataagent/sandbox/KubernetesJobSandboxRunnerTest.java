package com.dataagent.sandbox;

import com.dataagent.model.sandbox.SandboxJobState;
import com.dataagent.model.sandbox.SandboxJobStatus;
import com.dataagent.model.sandbox.SandboxK8sProperties;
import com.dataagent.model.config.ExportStorageProperties;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.PodSpec;
import io.fabric8.kubernetes.api.model.VolumeMount;
import io.fabric8.kubernetes.api.model.batch.v1.Job;
import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KubernetesJobSandboxRunnerTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void submittedJobEnforcesSecurityIsolationAndMinimalConfig(boolean separateStorageEndpoint) throws Exception {
        AtomicReference<String> postedJobJson = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/apis/batch/v1/namespaces/agent-sandbox/jobs", exchange -> {
            if ("GET".equals(exchange.getRequestMethod())) {
                writeResponse(exchange, 404, "application/json", "{\"kind\":\"Status\",\"status\":\"Failure\",\"code\":404}");
                return;
            }
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            postedJobJson.set(body);
            writeResponse(exchange, 201, "application/json", body);
        });
        server.start();
        try (KubernetesClient client = localClient(server.getAddress().getPort())) {
            SandboxK8sProperties k8sProperties = new SandboxK8sProperties();
            if (separateStorageEndpoint) {
                new Binder(new MapConfigurationPropertySource(Map.of(
                        "app.sandbox.k8s.storage-endpoint", "http://host.docker.internal:9000")))
                        .bind("app.sandbox.k8s", Bindable.ofInstance(k8sProperties));
            }
            ExportStorageProperties storageProperties = new ExportStorageProperties();
            KubernetesJobSandboxRunner runner = new KubernetesJobSandboxRunner(client, k8sProperties, storageProperties);

            UUID jobId = UUID.randomUUID();
            String k8sJobName = runner.submitFormatJob(
                    jobId,
                    "raw/" + jobId + "/",
                    "scripts/" + jobId + "/format.py",
                    "output/" + jobId + "/");

            assertNotNull(postedJobJson.get());
            Job created = client.getKubernetesSerialization().unmarshal(postedJobJson.get(), Job.class);
            assertEquals(k8sJobName, created.getMetadata().getName());
            assertEquals("agent-sandbox", created.getMetadata().getNamespace());
            assertEquals(0, created.getSpec().getBackoffLimit());
            assertEquals(1800L, created.getSpec().getActiveDeadlineSeconds());
            assertEquals(600, created.getSpec().getTtlSecondsAfterFinished());

            PodSpec podSpec = created.getSpec().getTemplate().getSpec();
            assertEquals(Boolean.FALSE, podSpec.getAutomountServiceAccountToken());
            assertEquals(1, podSpec.getInitContainers().size());
            assertEquals(2, podSpec.getContainers().size());

            Container initContainer = podSpec.getInitContainers().get(0);
            assertEquals("storage-fetcher", initContainer.getName());
            assertTrue(usesStaticS3Secret(initContainer));
            String expectedStorageEndpoint = separateStorageEndpoint
                    ? "http://host.docker.internal:9000" : storageProperties.getEndpoint();
            assertEquals(expectedStorageEndpoint, initContainer.getEnv().stream()
                    .filter(variable -> "S3_ENDPOINT".equals(variable.getName())).findFirst().orElseThrow().getValue());

            Container mainContainer = podSpec.getContainers().stream()
                    .filter(c -> "python-formatter".equals(c.getName())).findFirst().orElseThrow();
            assertEquals(Boolean.TRUE, mainContainer.getSecurityContext().getRunAsNonRoot());
            assertEquals(Boolean.TRUE, mainContainer.getSecurityContext().getReadOnlyRootFilesystem());
            assertEquals(Boolean.FALSE, mainContainer.getSecurityContext().getAllowPrivilegeEscalation());
            assertEquals(List.of("ALL"), mainContainer.getSecurityContext().getCapabilities().getDrop());
            assertFalse(usesStaticS3Secret(mainContainer), "MainContainer must never receive S3 secrets");
            assertTrue(hasMount(mainContainer, "/work/input", true));
            assertTrue(hasMount(mainContainer, "/work/script", true));
            assertTrue(hasMount(mainContainer, "/work/output", false));
            assertTrue(hasMount(mainContainer, "/tmp", false), "MainContainer needs writable /tmp for xlsxwriter");

            Container uploader = podSpec.getContainers().stream()
                    .filter(c -> "storage-uploader".equals(c.getName())).findFirst().orElseThrow();
            assertTrue(usesStaticS3Secret(uploader));
            assertEquals(expectedStorageEndpoint, uploader.getEnv().stream()
                    .filter(variable -> "S3_ENDPOINT".equals(variable.getName())).findFirst().orElseThrow().getValue());
            assertEquals(10002L, uploader.getSecurityContext().getRunAsUser());
            JsonNode postedTree = JSON_MAPPER.readTree(postedJobJson.get());
            assertEquals("agent-sandbox", postedTree.at("/metadata/namespace").asString());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void inspectJobReportsRunningSucceededAndFailedWithPodLogs() throws Exception {
        AtomicReference<String> jobStatusJson = new AtomicReference<>("{\"active\":1}");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/apis/batch/v1/namespaces/agent-sandbox/jobs/excel-export-check", exchange -> {
            String payload = "{\"apiVersion\":\"batch/v1\",\"kind\":\"Job\",\"metadata\":{\"name\":\"excel-export-check\",\"namespace\":\"agent-sandbox\"},\"status\":"
                    + jobStatusJson.get() + "}";
            writeResponse(exchange, 200, "application/json", payload);
        });
        server.createContext("/api/v1/namespaces/agent-sandbox/pods/excel-export-check-pod/log", exchange ->
                writeResponse(exchange, 200, "text/plain", "Traceback: ValueError: bad format script"));
        server.createContext("/api/v1/namespaces/agent-sandbox/pods", exchange ->
                writeResponse(exchange, 200, "application/json",
                        "{\"apiVersion\":\"v1\",\"kind\":\"PodList\",\"metadata\":{\"resourceVersion\":\"1\"},\"items\":[{\"metadata\":{\"name\":\"excel-export-check-pod\",\"namespace\":\"agent-sandbox\"}}]}"));
        server.start();
        try (KubernetesClient client = localClient(server.getAddress().getPort())) {
            KubernetesJobSandboxRunner runner = new KubernetesJobSandboxRunner(
                    client, new SandboxK8sProperties(), new ExportStorageProperties());

            assertEquals(SandboxJobStatus.RUNNING, runner.inspectJob("excel-export-check").status());

            jobStatusJson.set("{\"succeeded\":1}");
            assertEquals(SandboxJobStatus.SUCCEEDED, runner.inspectJob("excel-export-check").status());

            jobStatusJson.set("{\"failed\":1}");
            SandboxJobState failed = runner.inspectJob("excel-export-check");
            assertEquals(SandboxJobStatus.FAILED, failed.status());
            assertTrue(failed.failureLog().contains("bad format script"));
        } finally {
            server.stop(0);
        }
    }

    private static KubernetesClient localClient(int port) {
        Config config = new ConfigBuilder()
                .withMasterUrl("http://127.0.0.1:" + port)
                .withTrustCerts(true)
                .withNamespace("agent-sandbox")
                .build();
        return new KubernetesClientBuilder().withConfig(config).build();
    }

    private static void writeResponse(HttpExchange exchange, int status, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", contentType);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }

    private static boolean usesStaticS3Secret(Container container) {
        return container.getEnvFrom() != null && container.getEnvFrom().stream()
                .anyMatch(source -> source.getSecretRef() != null
                        && "sandbox-s3-credentials".equals(source.getSecretRef().getName()));
    }

    private static boolean hasMount(Container container, String mountPath, boolean expectedReadOnly) {
        for (VolumeMount mount : container.getVolumeMounts()) {
            if (mountPath.equals(mount.getMountPath())) {
                return Boolean.valueOf(expectedReadOnly).equals(mount.getReadOnly());
            }
        }
        return false;
    }
}
