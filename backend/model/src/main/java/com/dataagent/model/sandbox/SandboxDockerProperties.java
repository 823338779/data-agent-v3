package com.dataagent.model.sandbox;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** 远程 Docker Engine 连接和一次性 Python 容器配置。 */
@Getter
@Setter
@ConfigurationProperties(prefix = "app.sandbox.docker")
public class SandboxDockerProperties {
    private String host = "https://docker-host:2376";
    private String keyStore;
    private String keyStorePassword;
    private String trustStore;
    private String trustStorePassword;
    private String image = "data-agent/python-sandbox:local";
    /** 上传容器访问对象存储的地址；未配置时使用后端存储地址。 */
    private String storageEndpoint;
    private String uploaderNetwork = "bridge";
    private long activeDeadlineSeconds = 1800;
    private int requestTimeoutSeconds = 10;
    private long nanoCpus = 2000000000L;
    private long memoryBytes = 2147483648L;
    private long pidsLimit = 128;
    private long tmpSizeBytes = 67108864L;
}
