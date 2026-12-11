package com.dataagent.sandbox;

import com.dataagent.model.sandbox.SandboxJobState;
import com.dataagent.model.sandbox.SandboxJobStatus;
import com.dataagent.model.sandbox.SandboxK8sProperties;
import com.dataagent.model.config.ExportStorageProperties;
import io.fabric8.kubernetes.api.model.CapabilitiesBuilder;
import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.ContainerBuilder;
import io.fabric8.kubernetes.api.model.EmptyDirVolumeSourceBuilder;
import io.fabric8.kubernetes.api.model.EnvFromSourceBuilder;
import io.fabric8.kubernetes.api.model.EnvVar;
import io.fabric8.kubernetes.api.model.EnvVarBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodSpecBuilder;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.ResourceRequirements;
import io.fabric8.kubernetes.api.model.ResourceRequirementsBuilder;
import io.fabric8.kubernetes.api.model.SecurityContext;
import io.fabric8.kubernetes.api.model.SecurityContextBuilder;
import io.fabric8.kubernetes.api.model.VolumeBuilder;
import io.fabric8.kubernetes.api.model.VolumeMountBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.Job;
import io.fabric8.kubernetes.api.model.batch.v1.JobBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.JobStatus;
import io.fabric8.kubernetes.client.KubernetesClient;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 通过 Kubernetes batch/v1 Job 在 agent-sandbox 命名空间拉起隔离 Pod 执行 Python 流式排版。 */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "app.export", name = "enabled", havingValue = "true")
public class KubernetesJobSandboxRunner implements SandboxJobRunner {

    private static final String WORK_VOLUME_NAME = "work";
    private static final String MAIN_CONTAINER_NAME = "python-formatter";

    private final KubernetesClient kubernetesClient;
    private final SandboxK8sProperties k8sProperties;
    private final ExportStorageProperties storageProperties;

    @Override
    public String submitFormatJob(UUID jobId, String rawPrefix, String scriptObjectKey, String outputPrefix) {
        String k8sJobName = "excel-export-" + jobId.toString().replace("-", "").substring(0, 20);
        SecurityContext hardenedContext = new SecurityContextBuilder()
                .withRunAsNonRoot(true)
                .withRunAsUser(10001L)
                .withReadOnlyRootFilesystem(true)
                .withAllowPrivilegeEscalation(false)
                .withCapabilities(new CapabilitiesBuilder().withDrop("ALL").build())
                .build();

        Map<String, Quantity> requests = new LinkedHashMap<>();
        requests.put("cpu", new Quantity(k8sProperties.getCpuRequest()));
        requests.put("memory", new Quantity(k8sProperties.getMemoryRequest()));
        Map<String, Quantity> limits = new LinkedHashMap<>();
        limits.put("cpu", new Quantity(k8sProperties.getCpuLimit()));
        limits.put("memory", new Quantity(k8sProperties.getMemoryLimit()));
        limits.put("ephemeral-storage", new Quantity(k8sProperties.getEphemeralStorageLimit()));
        ResourceRequirements mainResources = new ResourceRequirementsBuilder()
                .withRequests(requests)
                .withLimits(limits)
                .build();

        Container initFetcher = new ContainerBuilder()
                .withName("storage-fetcher")
                .withImage(k8sProperties.getImage())
                .withImagePullPolicy(k8sProperties.getImagePullPolicy())
                .withCommand("python3", "/opt/agent-sandbox/storage_helper.py", "fetch")
                .withSecurityContext(hardenedContext)
                .withEnv(storageEnvVars(rawPrefix, scriptObjectKey, outputPrefix))
                .withEnvFrom(new EnvFromSourceBuilder()
                        .withNewSecretRef().withName(k8sProperties.getS3CredentialsSecretName()).endSecretRef()
                        .build())
                .withVolumeMounts(
                        new VolumeMountBuilder().withName(WORK_VOLUME_NAME).withMountPath("/work/input").withSubPath("input").build(),
                        new VolumeMountBuilder().withName(WORK_VOLUME_NAME).withMountPath("/work/script").withSubPath("script").build())
                .build();

        SecurityContext uploaderContext = new SecurityContextBuilder()
                .withRunAsNonRoot(true)
                .withRunAsUser(10002L)
                .withReadOnlyRootFilesystem(true)
                .withAllowPrivilegeEscalation(false)
                .withCapabilities(new CapabilitiesBuilder().withDrop("ALL").build())
                .build();

        Container mainFormatter = new ContainerBuilder()
                .withName(MAIN_CONTAINER_NAME)
                .withImage(k8sProperties.getImage())
                .withImagePullPolicy(k8sProperties.getImagePullPolicy())
                .withCommand("/opt/agent-sandbox/entrypoint.sh")
                .withSecurityContext(hardenedContext)
                .withResources(mainResources)
                .withVolumeMounts(
                        new VolumeMountBuilder().withName(WORK_VOLUME_NAME).withMountPath("/work/input").withSubPath("input").withReadOnly(true).build(),
                        new VolumeMountBuilder().withName(WORK_VOLUME_NAME).withMountPath("/work/script").withSubPath("script").withReadOnly(true).build(),
                        new VolumeMountBuilder().withName(WORK_VOLUME_NAME).withMountPath("/work/output").withSubPath("output").withReadOnly(false).build(),
                        new VolumeMountBuilder().withName(WORK_VOLUME_NAME).withMountPath("/tmp").withSubPath("tmp").withReadOnly(false).build())
                .build();

        Container uploader = new ContainerBuilder()
                .withName("storage-uploader")
                .withImage(k8sProperties.getImage())
                .withImagePullPolicy(k8sProperties.getImagePullPolicy())
                .withCommand("python3", "/opt/agent-sandbox/storage_helper.py", "upload")
                .withSecurityContext(uploaderContext)
                .withEnv(storageEnvVars(rawPrefix, scriptObjectKey, outputPrefix))
                .withEnvFrom(new EnvFromSourceBuilder()
                        .withNewSecretRef().withName(k8sProperties.getS3CredentialsSecretName()).endSecretRef()
                        .build())
                .withVolumeMounts(
                        new VolumeMountBuilder().withName(WORK_VOLUME_NAME).withMountPath("/work/output").withSubPath("output").withReadOnly(true).build(),
                        new VolumeMountBuilder().withName(WORK_VOLUME_NAME).withMountPath("/tmp").withSubPath("uploader-tmp").withReadOnly(false).build())
                .build();

        PodSpecBuilder podSpecBuilder = new PodSpecBuilder()
                .withRestartPolicy("Never")
                .withAutomountServiceAccountToken(false)
                .withInitContainers(initFetcher)
                .withContainers(mainFormatter, uploader)
                .withVolumes(new VolumeBuilder()
                        .withName(WORK_VOLUME_NAME)
                        .withEmptyDir(new EmptyDirVolumeSourceBuilder().build())
                        .build());
        if (k8sProperties.getRuntimeClassName() != null && !k8sProperties.getRuntimeClassName().isBlank()) {
            podSpecBuilder.withRuntimeClassName(k8sProperties.getRuntimeClassName());
        }
        if (k8sProperties.getNodeSelector() != null && !k8sProperties.getNodeSelector().isEmpty()) {
            podSpecBuilder.withNodeSelector(k8sProperties.getNodeSelector());
        }

        Job job = new JobBuilder()
                .withNewMetadata()
                .withName(k8sJobName)
                .withNamespace(k8sProperties.getNamespace())
                .addToLabels("app", "data-agent-excel-sandbox")
                .addToLabels("export-job-id", jobId.toString())
                .endMetadata()
                .withNewSpec()
                .withBackoffLimit(0)
                .withActiveDeadlineSeconds(k8sProperties.getActiveDeadlineSeconds())
                .withTtlSecondsAfterFinished(k8sProperties.getTtlSecondsAfterFinished())
                .withNewTemplate()
                .withNewMetadata()
                .addToLabels("app", "data-agent-excel-sandbox")
                .addToLabels("export-job-id", jobId.toString())
                .endMetadata()
                .withSpec(podSpecBuilder.build())
                .endTemplate()
                .endSpec()
                .build();

        Job existing = kubernetesClient.batch().v1().jobs().inNamespace(k8sProperties.getNamespace()).withName(k8sJobName).get();
        if (existing == null) {
            kubernetesClient.batch().v1().jobs().inNamespace(k8sProperties.getNamespace()).resource(job).create();
        }
        return k8sJobName;
    }

    @Override
    public SandboxJobState inspectJob(String k8sJobName) {
        Job job = kubernetesClient.batch().v1().jobs().inNamespace(k8sProperties.getNamespace()).withName(k8sJobName).get();
        if (job == null) {
            return new SandboxJobState(SandboxJobStatus.FAILED, "找不到对应的 K8s 沙箱 Job：" + k8sJobName);
        }
        JobStatus status = job.getStatus();
        if (status != null && status.getSucceeded() != null && status.getSucceeded() > 0) {
            return new SandboxJobState(SandboxJobStatus.SUCCEEDED, null);
        }
        if (status != null && status.getFailed() != null && status.getFailed() > 0) {
            return new SandboxJobState(SandboxJobStatus.FAILED, readMainContainerLogs(k8sJobName));
        }
        return new SandboxJobState(SandboxJobStatus.RUNNING, null);
    }

    private List<EnvVar> storageEnvVars(String rawPrefix, String scriptObjectKey, String outputPrefix) {
        List<EnvVar> env = new ArrayList<>();
        String storageEndpoint = k8sProperties.getStorageEndpoint() == null
                ? storageProperties.getEndpoint() : k8sProperties.getStorageEndpoint();
        env.add(new EnvVarBuilder().withName("S3_ENDPOINT").withValue(storageEndpoint).build());
        env.add(new EnvVarBuilder().withName("S3_REGION").withValue(storageProperties.getRegion()).build());
        env.add(new EnvVarBuilder().withName("S3_BUCKET").withValue(storageProperties.getBucket()).build());
        env.add(new EnvVarBuilder().withName("S3_PATH_STYLE").withValue(Boolean.toString(storageProperties.isPathStyleAccess())).build());
        env.add(new EnvVarBuilder().withName("S3_RAW_PREFIX").withValue(rawPrefix).build());
        env.add(new EnvVarBuilder().withName("S3_SCRIPT_KEY").withValue(scriptObjectKey).build());
        env.add(new EnvVarBuilder().withName("S3_OUTPUT_PREFIX").withValue(outputPrefix).build());
        return env;
    }

    private String readMainContainerLogs(String k8sJobName) {
        List<Pod> pods = kubernetesClient.pods().inNamespace(k8sProperties.getNamespace())
                .withLabel("job-name", k8sJobName)
                .list()
                .getItems();
        if (pods.isEmpty()) {
            return "沙箱 Job 执行失败，未找到关联 Pod 日志。";
        }
        String podName = pods.get(0).getMetadata().getName();
        List<String> containerOrder = List.of(MAIN_CONTAINER_NAME, "storage-fetcher", "storage-uploader");
        for (String containerName : containerOrder) {
            try {
                String log = kubernetesClient.pods().inNamespace(k8sProperties.getNamespace())
                        .withName(podName)
                        .inContainer(containerName)
                        .tailingLines(k8sProperties.getTailLogLines())
                        .getLog();
                if (log != null && !log.isBlank()) {
                    String trimmed = log.length() > 4000 ? log.substring(log.length() - 4000) : log;
                    return "[" + containerName + "] " + trimmed;
                }
            } catch (RuntimeException ignored) {
            }
        }
        return "沙箱 Job 执行失败（Pod " + podName + " 无可用容器日志）。";
    }
}
