package com.dataagent.sandbox;

import com.dataagent.model.sandbox.PythonOutput;
import com.dataagent.model.sandbox.SandboxK8sProperties;
import com.dataagent.model.sandbox.SandboxStorageProperties;
import io.fabric8.kubernetes.api.model.ConfigMap;
import io.fabric8.kubernetes.api.model.ConfigMapBuilder;
import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.ContainerBuilder;
import io.fabric8.kubernetes.api.model.ContainerState;
import io.fabric8.kubernetes.api.model.ContainerStatus;
import io.fabric8.kubernetes.api.model.DeletionPropagation;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodSpec;
import io.fabric8.kubernetes.api.model.PodSpecBuilder;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.VolumeMount;
import io.fabric8.kubernetes.api.model.VolumeMountBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.Job;
import io.fabric8.kubernetes.api.model.batch.v1.JobBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.JobStatus;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.RequestConfig;
import io.fabric8.kubernetes.client.RequestConfigBuilder;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "app.sandbox", name = "enabled", havingValue = "true")
public class KubernetesPythonJobRunner implements PythonJobRunner {
    private static final Logger LOG = LoggerFactory.getLogger(KubernetesPythonJobRunner.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String RUNNER = "python-runner";
    private static final String UPLOADER = "file-uploader";
    private final KubernetesClient client;
    private final SandboxK8sProperties k8s;
    private final SandboxStorageProperties storage;

    @Override
    public PythonOutput run(UUID runId, String code, String outputPrefix) {
        String name = "python-" + runId;
        String namespace = k8s.getNamespace();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(k8s.getActiveDeadlineSeconds());
        try {
            Job job = within(deadline).batch().v1().jobs().inNamespace(namespace)
                    .resource(job(name, runId, outputPrefix)).create();
            ConfigMap script = new ConfigMapBuilder()
                    .withNewMetadata().withName(name).withNamespace(namespace)
                    .addNewOwnerReference().withApiVersion("batch/v1").withKind("Job")
                    .withName(name).withUid(job.getMetadata().getUid()).endOwnerReference().endMetadata()
                    .withImmutable(true).addToData("main.py", code).build();
            within(deadline).configMaps().inNamespace(namespace).resource(script).create();
            PythonOutput output = await(name, deadline);
            remainingMillis(deadline);
            return output;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("沙箱执行中断", interrupted);
        } catch (KubernetesClientException failure) {
            remainingMillis(deadline);
            LOG.warn("沙箱 {} 集群请求失败，状态码 {}", runId, failure.getCode());
            throw new IllegalStateException("沙箱集群请求失败");
        } finally {
            boolean interrupted = Thread.interrupted();
            try {
                cleanup(name, () -> client.batch().v1().jobs().inNamespace(namespace).withName(name)
                        .withPropagationPolicy(DeletionPropagation.FOREGROUND).delete());
                cleanup(name, () -> client.configMaps().inNamespace(namespace).withName(name).delete());
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
    }

    private void cleanup(String name, Runnable delete) {
        try {
            delete.run();
        } catch (KubernetesClientException failure) {
            LOG.warn("清理沙箱 {} 失败，状态码 {}", name, failure.getCode());
        }
    }

    private Job job(String name, UUID runId, String prefix) {
        Container runner = container(RUNNER, "runner.py", 10001L)
                .addNewVolumeMount().withName("script").withMountPath("/work/script").withReadOnly(true).endVolumeMount()
                .addToVolumeMounts(mount("output", false), mount("tmp", false))
                .build();
        String endpoint = k8s.getStorageEndpoint() == null ? storage.getEndpoint() : k8s.getStorageEndpoint();
        Container uploader = container(UPLOADER, "uploader.py", 10002L)
                .addToVolumeMounts(mount("output", true), mount("upload-tmp", false))
                .addNewEnvFrom().withNewSecretRef().withName(k8s.getS3CredentialsSecretName()).endSecretRef().endEnvFrom()
                .addNewEnv().withName("S3_ENDPOINT").withValue(endpoint).endEnv()
                .addNewEnv().withName("S3_REGION").withValue(storage.getRegion()).endEnv()
                .addNewEnv().withName("S3_BUCKET").withValue(storage.getBucket()).endEnv()
                .addNewEnv().withName("S3_PATH_STYLE").withValue(Boolean.toString(storage.isPathStyleAccess())).endEnv()
                .addNewEnv().withName("S3_OUTPUT_PREFIX").withValue(prefix).endEnv()
                .build();
        PodSpec pod = new PodSpecBuilder().withRestartPolicy("Never").withAutomountServiceAccountToken(false)
                .withEnableServiceLinks(false).withRuntimeClassName(k8s.getRuntimeClassName())
                .withNodeSelector(k8s.getNodeSelector()).withInitContainers(runner).withContainers(uploader)
                .addNewVolume().withName("work").withNewEmptyDir().endEmptyDir().endVolume()
                .addNewVolume().withName("script").withNewConfigMap().withName(name).endConfigMap().endVolume()
                .build();
        Map<String, String> labels = Map.of("app", "data-agent-python-sandbox", "sandbox-run-id", runId.toString());
        return new JobBuilder().withNewMetadata().withName(name).withNamespace(k8s.getNamespace())
                .withLabels(labels).endMetadata().withNewSpec().withBackoffLimit(0)
                .withActiveDeadlineSeconds(k8s.getActiveDeadlineSeconds())
                .withTtlSecondsAfterFinished(k8s.getTtlSecondsAfterFinished())
                .withNewTemplate().withNewMetadata().withLabels(labels).endMetadata()
                .withSpec(pod).endTemplate().endSpec().build();
    }

    private ContainerBuilder container(String name, String entry, long uid) {
        return new ContainerBuilder().withName(name).withImage(k8s.getImage()).withImagePullPolicy(k8s.getImagePullPolicy())
                .withCommand("python3", "/opt/sandbox/" + entry)
                .withNewSecurityContext().withRunAsUser(uid).withRunAsNonRoot(true)
                .withReadOnlyRootFilesystem(true).withAllowPrivilegeEscalation(false)
                .withNewCapabilities().withDrop("ALL").endCapabilities().endSecurityContext()
                .withNewResources().addToRequests("cpu", new Quantity(k8s.getCpuRequest()))
                .addToRequests("memory", new Quantity(k8s.getMemoryRequest()))
                .addToLimits("cpu", new Quantity(k8s.getCpuLimit())).addToLimits("memory", new Quantity(k8s.getMemoryLimit()))
                .addToLimits("ephemeral-storage", new Quantity(k8s.getEphemeralStorageLimit())).endResources();
    }

    private VolumeMount mount(String directory, boolean readOnly) {
        return new VolumeMountBuilder().withName("work").withSubPath(directory).withReadOnly(readOnly)
                .withMountPath(directory.endsWith("tmp") ? "/tmp" : "/work/" + directory).build();
    }

    private int remainingMillis(long deadline) {
        long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
        if (remaining <= 0) throw new IllegalStateException("沙箱执行超时");
        return (int) Math.min(remaining, client.getConfiguration().getRequestTimeout());
    }

    private KubernetesClient within(long deadline) {
        RequestConfig request = new RequestConfigBuilder(client.getConfiguration().getRequestConfig())
                .withRequestTimeout(remainingMillis(deadline)).build();
        return client.newClient(request).adapt(KubernetesClient.class);
    }

    private PythonOutput await(String name, long deadline) throws InterruptedException {
        String namespace = k8s.getNamespace();
        while (System.nanoTime() < deadline) {
            Job job = within(deadline).batch().v1().jobs().inNamespace(namespace).withName(name).get();
            if (job == null) throw new IllegalStateException("沙箱任务已丢失");
            JobStatus status = job.getStatus();
            if (status != null && status.getConditions().stream()
                    .anyMatch(c -> "DeadlineExceeded".equals(c.getReason()) && "True".equals(c.getStatus()))) {
                throw new IllegalStateException("沙箱执行超时");
            }
            List<Pod> pods = within(deadline).pods().inNamespace(namespace).withLabel("job-name", name).list().getItems();
            for (Pod pod : pods) {
                int completed = 0;
                List<ContainerStatus> statuses = new ArrayList<>(pod.getStatus().getInitContainerStatuses());
                statuses.addAll(pod.getStatus().getContainerStatuses());
                for (ContainerStatus container : statuses) {
                    ContainerState state = container.getState();
                    if (state.getWaiting() != null && Set.of("ImagePullBackOff", "ErrImagePull", "CreateContainerConfigError",
                            "InvalidImageName").contains(state.getWaiting().getReason())) {
                        throw new IllegalStateException("沙箱启动失败：" + state.getWaiting().getReason());
                    }
                    if (state.getTerminated() == null) continue;
                    int exit = state.getTerminated().getExitCode();
                    if (exit != 0) {
                        if (UPLOADER.equals(container.getName())) throw uploadError(pod, deadline);
                        if ("OOMKilled".equals(state.getTerminated().getReason())) {
                            throw new IllegalStateException("Python 超出内存上限，退出码 " + exit);
                        }
                        PythonOutput result = readOutput(pod, exit, deadline);
                        throw new IllegalStateException("Python 退出码 " + exit + "\n" + result.stdout() + result.stderr());
                    }
                    completed++;
                }
                if (completed == 2 && status != null && Integer.valueOf(1).equals(status.getSucceeded())) {
                    return readOutput(pod, 0, deadline);
                }
            }
            if (status != null && (Integer.valueOf(1).equals(status.getFailed()) || status.getConditions().stream()
                    .anyMatch(c -> "Failed".equals(c.getType()) && "True".equals(c.getStatus())))) {
                throw new IllegalStateException("沙箱任务失败");
            }
            TimeUnit.NANOSECONDS.sleep(Math.min(deadline - System.nanoTime(), TimeUnit.SECONDS.toNanos(1)));
        }
        throw new IllegalStateException("沙箱执行超时");
    }

    private String log(Pod pod, String container, long deadline) {
        return within(deadline).pods().inNamespace(k8s.getNamespace()).withName(pod.getMetadata().getName())
                .inContainer(container).limitBytes(110000).getLog().strip();
    }

    private PythonOutput readOutput(Pod pod, int exit, long deadline) {
        try {
            PythonOutput result = JSON.readValue(log(pod, RUNNER, deadline), PythonOutput.class);
            if (result.exitCode() == exit && result.stdout() != null && result.stderr() != null) return result;
        } catch (JacksonException invalid) {
            throw new IllegalStateException("沙箱输出不可读，退出码 " + exit);
        }
        throw new IllegalStateException("沙箱输出与退出状态不符");
    }

    private IllegalStateException uploadError(Pod pod, long deadline) {
        String message = switch (log(pod, UPLOADER, deadline)) {
            case "FILE_COUNT" -> "最多 10 个文件";
            case "FILE_SIZE" -> "单文件最多 10 MiB";
            case "TOTAL_SIZE" -> "文件总量最多 20 MiB";
            case "FILE_NAME", "FILE_TYPE" -> "只支持输出目录顶层的普通文件";
            default -> "请检查存储服务";
        };
        return new IllegalStateException("文件上传失败：" + message);
    }
}
