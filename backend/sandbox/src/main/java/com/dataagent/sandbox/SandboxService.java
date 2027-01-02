package com.dataagent.sandbox;

import com.dataagent.model.sandbox.PythonOutput;
import com.dataagent.model.sandbox.SandboxResult;
import com.dataagent.model.sandbox.SandboxRunRequest;
import com.dataagent.model.sandbox.SandboxStorageProperties;
import com.dataagent.model.sandbox.SandboxStsCredentials;
import com.dataagent.model.sandbox.WorkspaceFileSnapshot;
import com.dataagent.tool.sandbox.SandboxExecutor;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.UUID;

@Component
@RequiredArgsConstructor
public class SandboxService implements SandboxExecutor {
    private final PythonJobRunner runner;
    private final SandboxFileStore files;
    private final SandboxCredentialIssuer credentials;
    private final SandboxStorageProperties storage;

    @Override
    public SandboxResult execute(UUID userId, String sessionId, String code) {
        SandboxCredentialIssuer.validateSessionId(sessionId);
        UUID runId = UUID.randomUUID();
        String workspacePath = storage.getBucket() + "/" + userId + "/" + sessionId + "/workspaces";
        SandboxStsCredentials workspaceCreds = credentials.issueWorkspaceCredentials(userId, sessionId);
        Map<String, WorkspaceFileSnapshot> before = files.snapshotWorkspace(userId, sessionId);
        PythonOutput output = runner.run(new SandboxRunRequest(runId, code, workspacePath, workspaceCreds));
        try {
            return new SandboxResult(output.exitCode(), output.stdout(), output.stderr(),
                    files.listChangedWorkspaceFiles(userId, sessionId, before));
        } catch (RuntimeException failure) {
            throw new IllegalStateException("无法获取沙箱文件列表", failure);
        }
    }
}
