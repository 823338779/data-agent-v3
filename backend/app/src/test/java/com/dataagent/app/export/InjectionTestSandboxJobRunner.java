package com.dataagent.app.export;

import com.dataagent.model.sandbox.SandboxJobState;
import com.dataagent.sandbox.SandboxJobRunner;
import java.util.UUID;

final class InjectionTestSandboxJobRunner implements SandboxJobRunner {
    @Override
    public String submitFormatJob(UUID jobId, String rawPrefix, String scriptObjectKey, String outputPrefix) {
        throw new AssertionError("装配测试不应提交沙箱任务");
    }

    @Override
    public SandboxJobState inspectJob(String k8sJobName) {
        throw new AssertionError("装配测试不应查询沙箱任务");
    }
}
