package com.dataagent.app.export;

import com.dataagent.model.sandbox.SandboxJobStatus;
import com.dataagent.model.sandbox.SandboxJobState;
import com.dataagent.sandbox.SandboxJobRunner;
import java.util.UUID;

final class SucceededSandboxJobRunner implements SandboxJobRunner {
    @Override
    public String submitFormatJob(UUID jobId, String rawPrefix, String scriptObjectKey, String outputPrefix) {
        return "excel-export-1";
    }

    @Override
    public SandboxJobState inspectJob(String k8sJobName) {
        return new SandboxJobState(SandboxJobStatus.SUCCEEDED, null);
    }
}
