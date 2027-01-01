package com.dataagent.sandbox;

import com.dataagent.model.sandbox.PythonOutput;
import com.dataagent.model.sandbox.SandboxDockerProperties;
import com.dataagent.model.sandbox.SandboxRunRequest;
import com.dataagent.model.sandbox.SandboxStorageProperties;
import com.dataagent.model.sandbox.SandboxStsCredentials;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class DockerPythonJobRunnerTest {
    private final SandboxDockerProperties properties = new SandboxDockerProperties();
    private final SandboxStorageProperties storage = new SandboxStorageProperties();
    private final List<String> events = new CopyOnWriteArrayList<>();
    private final JsonMapper json = JsonMapper.builder().build();
    private final UUID runId = UUID.randomUUID();
    private final CountDownLatch polling = new CountDownLatch(1);
    private final CountDownLatch deleting = new CountDownLatch(1);
    private HttpServer server;
    private ExecutorService executor;
    private DockerPythonJobRunner runner;
    private volatile String scenario = "success";
    private volatile JsonNode runnerConfig;
    private volatile JsonNode uploaderConfig;
    private volatile JsonNode volumeConfig;
    private volatile JsonNode workspaceVolumeConfig;
    private volatile byte[] archive;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        executor = Executors.newCachedThreadPool();
        server.setExecutor(executor);
        server.createContext("/", this::serve);
        server.start();
        DockerEngineClient engine = new DockerEngineClient(HttpClient.newHttpClient(),
                URI.create("http://127.0.0.1:" + server.getAddress().getPort()), properties);
        storage.setSecretKey("private-secret");
        properties.setRequestTimeoutSeconds(2);
        runner = new DockerPythonJobRunner(engine, properties, storage);
    }

    @AfterEach
    void close() {
        server.stop(0);
        executor.shutdownNow();
    }

    private PythonOutput run() {
        SandboxStsCredentials uploadCreds = new SandboxStsCredentials(
                "ASIA-UPLOAD", "private-secret", "upload-session-token", Instant.now().plusSeconds(3600));
        return runner.run(new SandboxRunRequest(
                runId, "print('中文')", "sandbox/user/run/",
                "data-agent-exports/user/s1/workspaces", uploadCreds, uploadCreds));
    }

    @Test
    void runsOfflineThenUploadsAndCleansRemoteResources() throws Exception {
        assertEquals(new PythonOutput(0, "中文\n", ""), run());
        assertEquals(List.of("volume", "volume-ws", "create-runner", "archive", "start-runner", "inspect-runner",
                "log-runner", "create-uploader", "start-uploader", "inspect-uploader", "log-uploader",
                "delete-uploader", "delete-runner", "delete-volume", "delete-volume-ws"), events);
        assertEquals("python-" + runId, volumeConfig.path("Name").asString());
        assertEquals("rclone", workspaceVolumeConfig.path("Driver").asString());
        assertEquals("data-agent-exports/user/s1/workspaces", workspaceVolumeConfig.at("/DriverOpts/path").asString());
        assertEquals("full", workspaceVolumeConfig.at("/DriverOpts/vfs-cache-mode").asString());
        assertEquals("16M", workspaceVolumeConfig.at("/DriverOpts/vfs-read-chunk-size").asString());
        assertEquals("0s", workspaceVolumeConfig.at("/DriverOpts/vfs-write-back").asString());
        assertEquals(runId.toString(), volumeConfig.at("/Labels/sandbox-run-id").asString());
        assertEquals("none", runnerConfig.at("/HostConfig/NetworkMode").asString());
        assertEquals("10001:10001", runnerConfig.path("User").asString());
        assertTrue(runnerConfig.at("/HostConfig/ReadonlyRootfs").asBoolean());
        assertEquals("ALL", runnerConfig.at("/HostConfig/CapDrop/0").asString());
        assertEquals("no-new-privileges:true", runnerConfig.at("/HostConfig/SecurityOpt/0").asString());
        assertEquals(128, runnerConfig.at("/HostConfig/PidsLimit").asInt());
        assertEquals(2147483648L, runnerConfig.at("/HostConfig/Memory").asLong());
        assertEquals(2000000000L, runnerConfig.at("/HostConfig/NanoCpus").asLong());
        assertEquals("no", runnerConfig.at("/HostConfig/RestartPolicy/Name").asString());
        assertEquals("false", runnerConfig.at("/HostConfig/LogConfig/Config/compress").asString());
        assertFalse(runnerConfig.toString().contains("S3_"));
        assertFalse(runnerConfig.toString().contains("docker.sock"));
        assertEquals("/workspace", runnerConfig.path("WorkingDir").asString());
        assertFalse(runnerConfig.at("/HostConfig/Mounts/0/ReadOnly").asBoolean());
        assertEquals("volume", runnerConfig.at("/HostConfig/Mounts/1/Type").asString());
        assertEquals("python-" + runId + "-ws", runnerConfig.at("/HostConfig/Mounts/1/Source").asString());
        assertEquals("/workspace", runnerConfig.at("/HostConfig/Mounts/1/Target").asString());
        assertFalse(runnerConfig.at("/HostConfig/Mounts/1/ReadOnly").asBoolean());
        assertEquals(1, uploaderConfig.at("/HostConfig/Mounts").size());
        assertTrue(uploaderConfig.at("/HostConfig/Mounts/0/ReadOnly").asBoolean());
        assertEquals("10002:10002", uploaderConfig.path("User").asString());
        assertTrue(uploaderConfig.path("Env").toString().contains("S3_ACCESS_KEY=ASIA-UPLOAD"));
        assertTrue(uploaderConfig.path("Env").toString().contains("S3_SECRET_KEY=private-secret"));
        assertTrue(uploaderConfig.path("Env").toString().contains("S3_SESSION_TOKEN=upload-session-token"));
        assertEquals("/opt/sandbox/uploader.py", uploaderConfig.at("/Cmd/1").asString());
        try (TarArchiveInputStream tar = new TarArchiveInputStream(new ByteArrayInputStream(archive))) {
            TarArchiveEntry scriptDirectory = tar.getNextEntry();
            assertEquals("script/", scriptDirectory.getName());
            assertEquals(0555, scriptDirectory.getMode());
            assertEquals(0, scriptDirectory.getLongUserId());
            TarArchiveEntry script = tar.getNextEntry();
            assertEquals("script/main.py", script.getName());
            assertEquals(0444, script.getMode());
            assertEquals("print('中文')", new String(tar.readAllBytes(), StandardCharsets.UTF_8));
            TarArchiveEntry output = tar.getNextEntry();
            assertEquals("output/", output.getName());
            assertEquals(0777, output.getMode());
            assertNull(tar.getNextEntry());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"oom", "exit", "invalid", "upload", "upload-secret", "create-error", "archive-error"})
    void cleansUpOnEveryFailureWithoutExposingSecrets(String failure) {
        scenario = failure;
        IllegalStateException error = assertThrows(IllegalStateException.class, this::run);
        assertFalse(error.getMessage().contains("private-secret"));
        if ("exit".equals(failure)) assertTrue(error.getMessage().contains("bad script"));
        if ("oom".equals(failure)) assertTrue(error.getMessage().contains("内存"));
        if ("upload".equals(failure)) assertTrue(error.getMessage().contains("最多 10 个文件"));
        if (!failure.startsWith("upload")) assertFalse(events.contains("create-uploader"));
        assertEquals(List.of("delete-uploader", "delete-runner", "delete-volume", "delete-volume-ws"),
                events.subList(events.size() - 4, events.size()));
    }

    @Test
    void timesOutDuringPollingAndRemovesContainers() {
        scenario = "wait";
        properties.setActiveDeadlineSeconds(1);
        assertTrue(assertThrows(IllegalStateException.class, this::run).getMessage().contains("超时"));
        assertTrue(events.contains("delete-volume"));
        assertTrue(events.contains("delete-volume-ws"));
    }

    @Test
    void rejectsLogResponseAfterDeadline() {
        scenario = "slow-log";
        properties.setActiveDeadlineSeconds(1);
        assertTrue(assertThrows(IllegalStateException.class, this::run).getMessage().contains("超时"));
        assertFalse(events.contains("create-uploader"));
        assertTrue(events.contains("delete-volume"));
    }

    @Test
    void preservesInterruptionAfterCleanup() throws Exception {
        scenario = "wait";
        List<Throwable> failures = new CopyOnWriteArrayList<>();
        Thread waiting = new Thread(() -> {
            try {
                assertThrows(IllegalStateException.class, this::run);
                assertTrue(Thread.currentThread().isInterrupted());
            } catch (Throwable failure) {
                failures.add(failure);
            }
        });
        waiting.start();
        assertTrue(polling.await(5, TimeUnit.SECONDS));
        waiting.interrupt();
        waiting.join(5000);
        assertFalse(waiting.isAlive());
        assertTrue(failures.isEmpty(), failures::toString);
        assertTrue(events.contains("delete-volume"));
    }

    @Test
    void continuesCleanupWhenFirstInterruptedDuringDelete() throws Exception {
        scenario = "cleanup-wait";
        List<Throwable> failures = new CopyOnWriteArrayList<>();
        Thread waiting = new Thread(() -> {
            try {
                assertEquals(0, run().exitCode());
                assertTrue(Thread.currentThread().isInterrupted());
            } catch (Throwable failure) {
                failures.add(failure);
            }
        });
        waiting.start();
        assertTrue(deleting.await(5, TimeUnit.SECONDS));
        waiting.interrupt();
        waiting.join(5000);
        assertFalse(waiting.isAlive());
        assertTrue(failures.isEmpty(), failures::toString);
        assertTrue(events.contains("delete-runner"), events::toString);
        assertTrue(events.contains("delete-volume"), events::toString);
    }

    private void serve(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath().replace("/v1.45", "");
        String method = exchange.getRequestMethod();
        byte[] body = exchange.getRequestBody().readAllBytes();
        boolean upload = path.contains("uploader");
        String container = upload ? "uploader" : "runner";
        int status = 200;
        byte[] result = "{}".getBytes(StandardCharsets.UTF_8);
        if ("DELETE".equals(method)) {
            events.add(path.startsWith("/volumes/")
                    ? (path.endsWith("-ws") ? "delete-volume-ws" : "delete-volume")
                    : "delete-" + container);
            if (upload && "cleanup-wait".equals(scenario)) {
                deleting.countDown();
                try {
                    Thread.sleep(1500);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            status = 204;
        } else if (path.equals("/volumes/create")) {
            JsonNode vol = json.readTree(body);
            if (vol.path("Name").asString().endsWith("-ws")) {
                events.add("volume-ws");
                workspaceVolumeConfig = vol;
            } else {
                events.add("volume");
                volumeConfig = vol;
            }
            status = 201;
        } else if (path.equals("/containers/create")) {
            upload = exchange.getRequestURI().getQuery().contains("uploader");
            container = upload ? "uploader" : "runner";
            events.add("create-" + container);
            if (upload) uploaderConfig = json.readTree(body);
            else runnerConfig = json.readTree(body);
            status = "create-error".equals(scenario) ? 500 : 201;
            result = json.writeValueAsBytes(Map.of("Id", "python-" + runId + "-" + container,
                    "message", "private-secret"));
        } else if (path.endsWith("/archive")) {
            events.add("archive");
            archive = body;
            if ("archive-error".equals(scenario)) status = 500;
        } else if (path.endsWith("/start")) {
            events.add("start-" + container);
            if (!upload && !path.startsWith("/volumes/") && "runner-delete-fail".equals(scenario)) {
                status = 500;
            } else {
                status = 204;
            }
        } else if (path.endsWith("/json")) {
            events.add("inspect-" + container);
            polling.countDown();
            int exit = upload ? (scenario.startsWith("upload") ? 1 : 0)
                    : ("exit".equals(scenario) ? 3 : 0);
            result = json.writeValueAsBytes(Map.of("State", Map.of("Running", "wait".equals(scenario),
                    "OOMKilled", "oom".equals(scenario), "ExitCode", exit)));
        } else if (path.endsWith("/logs")) {
            events.add("log-" + container);
            if ("slow-log".equals(scenario)) {
                try {
                    Thread.sleep(1500);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            String output = upload ? ("upload".equals(scenario) ? "FILE_COUNT\n"
                    : "upload-secret".equals(scenario) ? "private-secret" : "")
                    : "invalid".equals(scenario) ? "broken"
                    : json.writeValueAsString(new PythonOutput("exit".equals(scenario) ? 3 : 0,
                            "exit".equals(scenario) ? "bad script" : "中文\n", ""));
            byte[] payload = output.getBytes(StandardCharsets.UTF_8);
            result = ByteBuffer.allocate(8 + payload.length).put((byte) 1).put(new byte[3])
                    .putInt(payload.length).put(payload).array();
        } else {
            status = 404;
        }
        exchange.sendResponseHeaders(status, status == 204 ? -1 : result.length);
        if (status != 204) exchange.getResponseBody().write(result);
        exchange.close();
    }
}
