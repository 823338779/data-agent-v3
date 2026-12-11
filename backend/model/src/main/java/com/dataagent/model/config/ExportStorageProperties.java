package com.dataagent.model.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Excel 导出使用的 S3/MinIO 对象存储配置。 */
@Getter
@Setter
@ConfigurationProperties(prefix = "app.export.storage")
public class ExportStorageProperties {
    private String endpoint = "http://127.0.0.1:9000";
    private String region = "us-east-1";
    private String bucket = "data-agent-exports";
    private String accessKey = "minioadmin";
    private String secretKey = "minioadmin";
    private boolean pathStyleAccess = true;
    private boolean presignedDownloadEnabled = false;
    private long presignedTtlSeconds = 300L;
    private long retentionDays = 7L;
}
