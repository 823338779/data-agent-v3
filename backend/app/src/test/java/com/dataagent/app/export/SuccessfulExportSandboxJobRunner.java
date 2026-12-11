package com.dataagent.app.export;

import com.dataagent.model.sandbox.SandboxJobStatus;
import com.dataagent.model.sandbox.SandboxJobState;
import com.dataagent.sandbox.SandboxJobRunner;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

final class SuccessfulExportSandboxJobRunner implements SandboxJobRunner {
    private final OrchestratorTestObjectStore store;

    SuccessfulExportSandboxJobRunner(OrchestratorTestObjectStore store) {
        this.store = store;
    }

    @Override
    public String submitFormatJob(UUID jobId, String rawPrefix, String scriptObjectKey, String outputPrefix) {
        store.putBytes(outputPrefix + "sales.xlsx", new byte[]{1, 2, 3}, "application/octet-stream");
        store.putBytes(outputPrefix + "manifest.json",
                ("{\"artifactFileName\":\"sales.xlsx\",\"isZip\":false,\"partCount\":1,\"rowCount\":5000,\"fileSizeBytes\":98765}")
                        .getBytes(StandardCharsets.UTF_8),
                "application/json");
        return "excel-export-1";
    }

    @Override
    public SandboxJobState inspectJob(String k8sJobName) {
        return new SandboxJobState(SandboxJobStatus.SUCCEEDED, null);
    }
}
