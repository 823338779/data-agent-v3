package com.dataagent.model.sandbox;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Docker 宿主机受信任挂载服务（mTLS）连接配置。 */
@Getter
@Setter
@ConfigurationProperties(prefix = "app.sandbox.mount")
public class SandboxMountProperties {
    private String endpoint = "https://docker-host:8443";
    private String keyStore;
    private String keyStorePassword;
    private String trustStore;
    private String trustStorePassword;
    private int requestTimeoutSeconds = 10;
    private int flushTimeoutSeconds = 120;
}
