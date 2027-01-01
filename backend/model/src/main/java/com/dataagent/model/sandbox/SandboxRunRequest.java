package com.dataagent.model.sandbox;

import java.util.UUID;

/** 单次 Python 沙箱执行请求参数。 */
public record SandboxRunRequest(
        UUID runId,
        String code,
        String outputPrefix,
        String workspacePath,
        SandboxStsCredentials workspaceCredentials,
        SandboxStsCredentials uploadCredentials) {
}
