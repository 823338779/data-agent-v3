package com.dataagent.sandbox;

import com.dataagent.model.sandbox.SandboxJobState;
import java.util.UUID;

/** K8s 一次性沙箱排版 Job 的提交与状态检查接口。 */
public interface SandboxJobRunner {

    String submitFormatJob(UUID jobId, String rawPrefix, String scriptObjectKey, String outputPrefix);

    SandboxJobState inspectJob(String k8sJobName);
}
