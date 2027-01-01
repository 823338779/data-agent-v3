package com.dataagent.sandbox;

import com.dataagent.model.sandbox.PythonOutput;
import com.dataagent.model.sandbox.SandboxDockerProperties;
import com.dataagent.model.sandbox.SandboxRunRequest;
import com.dataagent.model.sandbox.SandboxStorageProperties;
import com.dataagent.model.sandbox.SandboxStsCredentials;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "app.sandbox", name = "enabled", havingValue = "true")
public class DockerPythonJobRunner implements PythonJobRunner {
    private static final Logger LOG = LoggerFactory.getLogger(DockerPythonJobRunner.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final DockerEngineClient engine;
    private final SandboxDockerProperties docker;
    private final SandboxStorageProperties storage;

    @Override
    public PythonOutput run(SandboxRunRequest request) {
        UUID runId = request.runId();
        String code = request.code();
        boolean bindWorkspace = request.workspaceHostPath() != null && !request.workspaceHostPath().isBlank();
        String volume = "python-" + runId;
        String workspaceVolume = volume + "-ws";
        String puller = volume + "-pull";
        String runner = volume + "-runner";
        String pusher = volume + "-push";
        String uploader = volume + "-uploader";
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(docker.getActiveDeadlineSeconds());
        Map<String, String> labels = Map.of("app", "data-agent-python-sandbox", "sandbox-run-id", runId.toString());
        boolean runnerStopped = false;
        boolean workspacePulled = false;
        RuntimeException primaryFailure = null;
        try {
            engine.command("POST", "/volumes/create", Map.of("Name", volume, "Labels", labels), deadline);
            if (!bindWorkspace) {
                engine.command("POST", "/volumes/create", Map.of("Name", workspaceVolume, "Labels", labels), deadline);
                engine.command("POST", "/containers/create?name=" + puller,
                        syncContainer(workspaceVolume, labels, "pull", request), deadline);
                engine.initWorkspaceDir(puller, deadline);
                engine.command("POST", "/containers/" + puller + "/start", null, deadline);
                int pullExit = await(puller, deadline);
                if (pullExit != 0) {
                    throw new IllegalStateException("工作区拉取失败，请检查 MinIO 存储服务");
                }
                workspacePulled = true;
            }
            engine.command("POST", "/containers/create?name=" + runner,
                    container(volume, workspaceVolume, labels, false, bindWorkspace, request), deadline);
            engine.uploadScript(runner, code, deadline);
            engine.command("POST", "/containers/" + runner + "/start", null, deadline);
            int exit = await(runner, deadline);
            PythonOutput output = readOutput(runner, exit, deadline);
            if (!bindWorkspace) {
                pushWorkspace(workspaceVolume, pusher, labels, request, deadline);
                workspacePulled = false;
            }
            if (exit != 0) {
                throw new IllegalStateException("Python 退出码 " + exit + "\n" + output.stdout() + output.stderr());
            }
            engine.command("POST", "/containers/create?name=" + uploader,
                    container(volume, workspaceVolume, labels, true, bindWorkspace, request), deadline);
            engine.command("POST", "/containers/" + uploader + "/start", null, deadline);
            int uploadExit = await(uploader, deadline);
            String uploadLog = engine.logs(uploader, deadline);
            if (uploadExit != 0) throw uploadError(uploadLog);
            engine.remainingNanos(deadline);
            return output;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            primaryFailure = new IllegalStateException("沙箱执行中断", interrupted);
            throw primaryFailure;
        } catch (RuntimeException failure) {
            primaryFailure = failure;
            throw failure;
        } finally {
            boolean interrupted = Thread.interrupted();
            try {
                interrupted |= cleanup("/containers/" + uploader + "?force=true");
                runnerStopped = deleteRequired("/containers/" + runner + "?force=true");
                if (!bindWorkspace && workspacePulled && runnerStopped) {
                    try {
                        long pushDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(Math.max(docker.getRequestTimeoutSeconds() * 3L, 30L));
                        pushWorkspace(workspaceVolume, pusher, labels, request, pushDeadline);
                    } catch (InterruptedException pushInterrupted) {
                        interrupted = true;
                        LOG.warn("工作区回写中断：{}", runId);
                    } catch (RuntimeException pushFailure) {
                        LOG.warn("工作区回写失败：{}", runId);
                    }
                }
                if (!bindWorkspace) {
                    interrupted |= cleanup("/containers/" + pusher + "?force=true");
                    interrupted |= cleanup("/containers/" + puller + "?force=true");
                }
                interrupted |= cleanup("/volumes/" + volume);
                if (!bindWorkspace) {
                    interrupted |= cleanup("/volumes/" + workspaceVolume);
                }
            } catch (InterruptedException stopInterrupted) {
                interrupted = true;
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
            if (!runnerStopped) {
                SandboxRunnerNotStoppedException notStopped = new SandboxRunnerNotStoppedException(
                        "无法确认 Python 容器已停止，禁止卸载工作区：" + runner);
                if (primaryFailure != null) {
                    notStopped.addSuppressed(primaryFailure);
                }
                throw notStopped;
            }
        }
    }

    private void pushWorkspace(String workspaceVolume, String pusher, Map<String, String> labels,
            SandboxRunRequest request, long deadline) throws InterruptedException {
        engine.command("POST", "/containers/create?name=" + pusher,
                syncContainer(workspaceVolume, labels, "push", request), deadline);
        engine.command("POST", "/containers/" + pusher + "/start", null, deadline);
        int pushExit = await(pusher, deadline);
        if (pushExit != 0) {
            throw new IllegalStateException("工作区回写 MinIO 失败");
        }
    }

    private Map<String, Object> syncContainer(String workspaceVolume, Map<String, String> labels,
            String mode, SandboxRunRequest request) {
        boolean readOnly = "push".equals(mode);
        Map<String, Object> host = baseHostConfig(docker.getUploaderNetwork());
        host.put("Mounts", List.of(Map.of("Type", "volume", "Source", workspaceVolume, "Target", "/workspace", "ReadOnly", readOnly)));
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("Image", docker.getImage());
        config.put("User", "10001:10001");
        config.put("WorkingDir", "/workspace");
        config.put("Entrypoint", List.of("python3"));
        config.put("Cmd", List.of("-I", "/opt/sandbox/workspace_sync.py", mode));
        config.put("Labels", labels);
        config.put("HostConfig", host);
        SandboxStsCredentials creds = request.workspaceCredentials();
        List<String> env = new ArrayList<>(List.of(
                "S3_ENDPOINT=" + storageEndpoint(),
                "S3_REGION=" + storage.getRegion(),
                "S3_BUCKET=" + storage.getBucket(),
                "S3_PATH_STYLE=" + storage.isPathStyleAccess(),
                "S3_WORKSPACE_PREFIX=" + request.workspacePrefix(),
                "S3_ACCESS_KEY=" + creds.accessKeyId(),
                "S3_SECRET_KEY=" + creds.secretAccessKey()));
        if (creds.sessionToken() != null && !creds.sessionToken().isBlank()) {
            env.add("S3_SESSION_TOKEN=" + creds.sessionToken());
        }
        config.put("Env", env);
        return config;
    }

    private Map<String, Object> container(String volume, String workspaceVolume, Map<String, String> labels,
            boolean uploader, boolean bindWorkspace, SandboxRunRequest request) {
        Map<String, Object> host = baseHostConfig(uploader ? docker.getUploaderNetwork() : "none");
        List<Map<String, Object>> mounts = new ArrayList<>();
        mounts.add(Map.of("Type", "volume", "Source", volume, "Target", "/work", "ReadOnly", uploader));
        if (!uploader) {
            if (bindWorkspace) {
                mounts.add(Map.of("Type", "bind", "Source", request.workspaceHostPath(), "Target", "/workspace", "ReadOnly", false));
            } else {
                mounts.add(Map.of("Type", "volume", "Source", workspaceVolume, "Target", "/workspace", "ReadOnly", false));
            }
        }
        host.put("Mounts", mounts);
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("Image", docker.getImage());
        config.put("User", uploader ? "10002:10002" : "10001:10001");
        config.put("WorkingDir", uploader ? "/work" : "/workspace");
        config.put("Entrypoint", List.of("python3"));
        config.put("Cmd", List.of("-I", "/opt/sandbox/" + (uploader ? "uploader.py" : "runner.py")));
        config.put("Labels", labels);
        config.put("HostConfig", host);
        if (uploader) {
            SandboxStsCredentials uploadCreds = request.uploadCredentials();
            List<String> env = new ArrayList<>(List.of(
                    "S3_ENDPOINT=" + storageEndpoint(),
                    "S3_REGION=" + storage.getRegion(),
                    "S3_BUCKET=" + storage.getBucket(),
                    "S3_PATH_STYLE=" + storage.isPathStyleAccess(),
                    "S3_OUTPUT_PREFIX=" + request.outputPrefix(),
                    "S3_ACCESS_KEY=" + uploadCreds.accessKeyId(),
                    "S3_SECRET_KEY=" + uploadCreds.secretAccessKey()));
            if (uploadCreds.sessionToken() != null && !uploadCreds.sessionToken().isBlank()) {
                env.add("S3_SESSION_TOKEN=" + uploadCreds.sessionToken());
            }
            config.put("Env", env);
        }
        return config;
    }

    private Map<String, Object> baseHostConfig(String networkMode) {
        Map<String, Object> host = new LinkedHashMap<>();
        host.put("NetworkMode", networkMode);
        host.put("ReadonlyRootfs", true);
        host.put("CapDrop", List.of("ALL"));
        host.put("SecurityOpt", List.of("no-new-privileges:true"));
        host.put("NanoCpus", docker.getNanoCpus());
        host.put("Memory", docker.getMemoryBytes());
        host.put("MemorySwap", docker.getMemoryBytes());
        host.put("PidsLimit", docker.getPidsLimit());
        host.put("RestartPolicy", Map.of("Name", "no"));
        host.put("Tmpfs", Map.of("/tmp", "rw,noexec,nosuid,nodev,size=" + docker.getTmpSizeBytes() + ",mode=1777"));
        host.put("LogConfig", Map.of("Type", "local", "Config",
                Map.of("max-size", "1m", "max-file", "1", "compress", "false")));
        return host;
    }

    private String storageEndpoint() {
        return docker.getStorageEndpoint() == null || docker.getStorageEndpoint().isBlank()
                ? storage.getEndpoint() : docker.getStorageEndpoint();
    }

    private int await(String container, long deadline) throws InterruptedException {
        while (true) {
            JsonNode state = engine.command("GET", "/containers/" + container + "/json", null, deadline).path("State");
            if (state.path("OOMKilled").asBoolean()) throw new IllegalStateException("Python 或文件上传超出内存上限");
            if (!state.path("Running").asBoolean()) return state.path("ExitCode").asInt();
            TimeUnit.NANOSECONDS.sleep(Math.min(engine.remainingNanos(deadline), TimeUnit.MILLISECONDS.toNanos(200)));
        }
    }

    private PythonOutput readOutput(String container, int exit, long deadline) throws InterruptedException {
        try {
            PythonOutput result = JSON.readValue(engine.logs(container, deadline), PythonOutput.class);
            if (result.exitCode() == exit && result.stdout() != null && result.stderr() != null) return result;
        } catch (JacksonException invalid) {
            throw new IllegalStateException("沙箱输出不可读，退出码 " + exit);
        }
        throw new IllegalStateException("沙箱输出与退出状态不符");
    }

    private IllegalStateException uploadError(String log) {
        String message = switch (log) {
            case "FILE_COUNT" -> "最多 10 个文件";
            case "FILE_SIZE" -> "单文件最多 10 MiB";
            case "TOTAL_SIZE" -> "文件总量最多 20 MiB";
            case "FILE_NAME", "FILE_TYPE" -> "只支持输出目录顶层的普通文件";
            default -> "请检查存储服务";
        };
        return new IllegalStateException("文件上传失败：" + message);
    }

    private boolean deleteRequired(String path) throws InterruptedException {
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(docker.getRequestTimeoutSeconds());
            engine.command("DELETE", path, null, deadline);
            return true;
        } catch (RuntimeException failure) {
            LOG.warn("Docker 容器强停清理失败：{}", path);
            return false;
        }
    }

    /** 清理期间收到的中断由调用方最后统一恢复，保证后续删除仍能发送。 */
    private boolean cleanup(String path) {
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(docker.getRequestTimeoutSeconds());
            engine.command("DELETE", path, null, deadline);
        } catch (InterruptedException interrupted) {
            LOG.warn("Docker 沙箱清理中断：{}", path);
            return true;
        } catch (RuntimeException failure) {
            LOG.warn("Docker 沙箱清理失败：{}", path);
        }
        return false;
    }
}
