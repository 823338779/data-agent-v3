package com.dataagent.model.sandbox;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.LinkedHashMap;
import java.util.Map;

/** K8s 沙箱 Job 调度与隔离配置。 */
@Getter
@Setter
@ConfigurationProperties(prefix = "app.sandbox.k8s")
public class SandboxK8sProperties {
    private String namespace = "agent-sandbox";
    private String kubeconfig;
    /** Pod 访问对象存储的地址；未配置时使用导出存储地址。 */
    private String storageEndpoint;
    private String image = "data-agent/excel-sandbox:latest";
    private String imagePullPolicy = "IfNotPresent";
    private String s3CredentialsSecretName = "sandbox-s3-credentials";
    private String runtimeClassName;
    private long activeDeadlineSeconds = 1800L;
    private int ttlSecondsAfterFinished = 600;
    private String cpuRequest = "500m";
    private String memoryRequest = "512Mi";
    private String cpuLimit = "2";
    private String memoryLimit = "2Gi";
    private String ephemeralStorageLimit = "20Gi";
    private int tailLogLines = 200;
    private Map<String, String> nodeSelector = new LinkedHashMap<>();
}
