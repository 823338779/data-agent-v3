package com.dataagent.sandbox;

import com.dataagent.model.sandbox.PythonOutput;
import com.dataagent.model.sandbox.SandboxK8sProperties;
import com.dataagent.model.sandbox.SandboxStorageProperties;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

class KubernetesPythonJobRunnerTest {
    private final SandboxK8sProperties props = new SandboxK8sProperties();
    private final List<String> events = new CopyOnWriteArrayList<>();
    private final JsonMapper json = JsonMapper.builder().build();
    private HttpServer server;
    private KubernetesClient client;
    private KubernetesPythonJobRunner runner;
    private volatile String scenario = "success";
    private volatile JsonNode job;
    private volatile JsonNode script;
    private int polls;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::serve);
        server.start();
        client = new KubernetesClientBuilder().withConfig(new ConfigBuilder()
                .withRequestRetryBackoffLimit(0).withMasterUrl("http://127.0.0.1:" + server.getAddress().getPort()).build()).build();
        runner = new KubernetesPythonJobRunner(client, props, new SandboxStorageProperties());
    }

    @AfterEach
    void close() {
        client.close();
        server.stop(0);
    }

    private PythonOutput run() {
        return runner.run(UUID.randomUUID(), "print(42)", "sandbox/user/run/");
    }

    @Test
    void waitsForBothContainersAndCleansUp() {
        assertEquals(new PythonOutput(0, "42", ""), run());
        assertTrue(polls >= 2);
        JsonNode pod = job.at("/spec/template/spec");
        assertEquals(1, pod.path("initContainers").size());
        assertEquals("python-runner", pod.at("/initContainers/0/name").asString());
        assertEquals(1, pod.path("containers").size());
        assertEquals("file-uploader", pod.at("/containers/0/name").asString());
        assertFalse(pod.toString().contains("/work/status"));
        assertFalse(pod.path("automountServiceAccountToken").asBoolean(true));
        assertEquals(0, job.at("/spec/backoffLimit").asInt(-1));
        assertEquals("uid1", script.at("/metadata/ownerReferences/0/uid").asString());
        assertEquals("print(42)", script.path("data").path("main.py").asString());
        assertTrue(pod.at("/initContainers/0/envFrom").isMissingNode());
        assertFalse(pod.at("/initContainers/0").toString().contains("S3_"));
        assertTrue(pod.at("/initContainers/0/securityContext/readOnlyRootFilesystem").asBoolean());
        assertEquals("sandbox-s3-credentials", pod.at("/containers/0/envFrom/0/secretRef/name").asString());
        assertEquals(List.of("log", "delete-job", "delete-script"), events);
    }

    @ParameterizedTest
    @ValueSource(strings = {"OOMKilled", "ImagePullBackOff", "upload", "invalid", "config", "timeout", "exit"})
    void cleansUpOnFailure(String failure) {
        scenario = failure;
        if ("timeout".equals(failure)) props.setActiveDeadlineSeconds(0);
        IllegalStateException error = assertThrows(IllegalStateException.class, this::run);
        assertFalse(error.getMessage().contains("private-secret"));
        if ("exit".equals(failure)) assertTrue(error.getMessage().contains("bad script"));
        assertTrue(events.contains("delete-job"));
        if (!"config".equals(failure)) assertTrue(events.contains("delete-script"));
    }

    @Test
    void reportsClusterDeadlineBeforeLocalTimer() {
        scenario = "cluster-deadline";
        IllegalStateException failure = assertThrows(IllegalStateException.class, this::run);
        assertTrue(failure.getMessage().contains("超时"), failure.getMessage());
    }

    @Test
    void rejectsSuccessAfterDeadline() {
        scenario = "slow-log";
        props.setActiveDeadlineSeconds(1);
        IllegalStateException failure = assertThrows(IllegalStateException.class, this::run);
        assertTrue(failure.getMessage().contains("超时"), failure.getMessage());
        assertTrue(events.contains("delete-job"));
    }

    @Test
    void preservesInterruption() throws InterruptedException {
        scenario = "wait";
        Thread waiting = new Thread(() -> {
            assertThrows(IllegalStateException.class, this::run);
            if (Thread.interrupted()) events.add("interrupted");
        });
        waiting.start();
        for (int i = 0; i < 100 && !events.contains("waiting"); i++) Thread.sleep(20);
        Thread.sleep(100);
        waiting.interrupt();
        waiting.join(5000);
        assertTrue(events.containsAll(List.of("delete-job", "delete-script", "interrupted")));
    }

    private void serve(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String payload;
        int status = 200;
        if ("DELETE".equals(exchange.getRequestMethod())) {
            events.add(path.contains("/jobs/") ? "delete-job" : "delete-script");
            payload = "{\"kind\":\"Status\",\"apiVersion\":\"v1\",\"status\":\"Success\"}";
        } else if ("POST".equals(exchange.getRequestMethod())) {
            payload = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (path.endsWith("/jobs")) {
                job = json.readTree(payload);
                payload = payload.replaceFirst("\"metadata\":\\{", "\"metadata\":{\"uid\":\"uid1\",");
            } else {
                script = json.readTree(payload);
                if (scenario.equals("config")) status = 403;
            }
        } else if (path.endsWith("/log")) {
            events.add("log");
            if (scenario.equals("slow-log")) java.util.concurrent.locks.LockSupport.parkNanos(1_200_000_000L);
            payload = switch (scenario) {
                case "upload", "invalid" -> "private-secret";
                case "exit" -> "{\"exitCode\":3,\"stdout\":\"\",\"stderr\":\"bad script\"}";
                default -> "{\"exitCode\":0,\"stdout\":\"42\",\"stderr\":\"\"}";
            };
        } else if (path.endsWith("/pods")) {
            String main = switch (scenario) {
                case "OOMKilled" -> "\"terminated\":{\"exitCode\":137,\"reason\":\"OOMKilled\"}";
                case "ImagePullBackOff" -> "\"waiting\":{\"reason\":\"ImagePullBackOff\"}";
                case "exit" -> "\"terminated\":{\"exitCode\":3}";
                default -> "\"terminated\":{\"exitCode\":0}";
            };
            String uploader = scenario.equals("OOMKilled") ? "\"running\":{}" :
                    "\"terminated\":{\"exitCode\":" + (scenario.equals("upload") ? 1 : 0) + "}";
            payload = """
                    {"kind":"PodList","apiVersion":"v1","items":[{"metadata":{"name":"pod"},"status":{"initContainerStatuses":[
                    {"name":"python-runner","state":{%s}}],"containerStatuses":[{"name":"file-uploader","state":{%s}}]}}]}
                    """.formatted(main, uploader);
        } else if (scenario.equals("cluster-deadline")) {
            payload = """
                    {"apiVersion":"batch/v1","kind":"Job","status":{"failed":1,
                    "conditions":[{"type":"Failed","status":"True","reason":"DeadlineExceeded"}]}}
                    """;
        } else {
            polls++;
            if (scenario.equals("wait")) events.add("waiting");
            int succeeded = scenario.equals("success") && polls == 1 || scenario.equals("wait") ? 0 : 1;
            payload = "{\"apiVersion\":\"batch/v1\",\"kind\":\"Job\",\"status\":{\"succeeded\":" + succeeded + "}}";
        }
        byte[] data = payload.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", path.endsWith("/log") ? "text/plain" : "application/json");
        exchange.sendResponseHeaders(status, data.length);
        try (exchange) {
            exchange.getResponseBody().write(data);
        }
    }
}
