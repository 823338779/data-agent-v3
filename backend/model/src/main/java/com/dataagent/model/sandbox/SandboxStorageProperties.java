package com.dataagent.model.sandbox;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** 沙箱输出使用的 S3/MinIO 对象存储配置。 */
@Getter
@Setter
@ConfigurationProperties(prefix = "app.sandbox.storage")
public class SandboxStorageProperties {
    private String endpoint = "http://127.0.0.1:9000";
    private String region = "us-east-1";
    private String bucket = "data-agent-exports";
    private String accessKey = "minioadmin";
    private String secretKey = "minioadmin";
    private String stsEndpoint;
    private String stsAccessKey;
    private String stsSecretKey;
    private String stsRoleArn = "arn:aws:iam:::role/data-agent-sandbox";
    private long stsDurationSeconds = 3600L;
    private boolean pathStyleAccess = true;
    private long retentionDays = 7L;
}
