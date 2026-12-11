package com.dataagent.app.export;

import java.util.UUID;

/** K8s 一次性沙箱排版 Job 的提交与状态检查接口。 */
public interface SandboxJobRunner {

    enum Status {
        RUNNING,
        SUCCEEDED,
        FAILED
    }

    record SandboxJobState(Status status, String failureLog) {
    }

    String submitFormatJob(UUID jobId, String rawPrefix, String scriptObjectKey, String outputPrefix);

    SandboxJobState inspectJob(String k8sJobName);
}
