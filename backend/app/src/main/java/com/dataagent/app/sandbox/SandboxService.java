package com.dataagent.app.sandbox;

import com.dataagent.model.sandbox.PythonOutput;
import com.dataagent.model.sandbox.SandboxDockerProperties;
import com.dataagent.model.sandbox.SandboxResult;
import com.dataagent.model.sandbox.SandboxRunRequest;
import com.dataagent.model.sandbox.SandboxStsCredentials;
import com.dataagent.model.sandbox.WorkspaceMountLease;
import com.dataagent.sandbox.PythonJobRunner;
import com.dataagent.sandbox.SandboxRunnerNotStoppedException;
import com.dataagent.sandbox.WorkspaceMountClient;
import com.dataagent.tool.sandbox.SandboxExecutor;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Component
@ConditionalOnProperty(prefix = "app.sandbox", name = "enabled", havingValue = "true")
@RequiredArgsConstructor
public class SandboxService implements SandboxExecutor {
    private static final Logger LOG = LoggerFactory.getLogger(SandboxService.class);
    private final PythonJobRunner runner;
    private final SandboxFileStore files;
    private final SandboxCredentialIssuer credentials;
    private final ObjectProvider<WorkspaceMountClient> mountClientProvider;
    private final SandboxDockerProperties docker;

    @Override
    public SandboxResult execute(UUID userId, String sessionId, String code) {
        UUID runId = UUID.randomUUID();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(docker.getActiveDeadlineSeconds());
        WorkspaceMountClient mountClient = mountClientProvider.getIfAvailable();
        boolean mounted = false;
        boolean unmountAttempted = false;
        boolean runnerConfirmedStopped = true;
        boolean completed = false;
        try {
            String workspacePrefix = SandboxCredentialIssuer.workspacePrefix(userId, sessionId);
            SandboxStsCredentials workspaceCreds = credentials.issueWorkspaceCredentials(userId, sessionId);
            SandboxStsCredentials uploadCreds = credentials.issueUploadCredentials(userId, runId);
            String hostPath = null;
            if (mountClient != null) {
                WorkspaceMountLease lease = mountClient.mount(userId, sessionId, runId, workspaceCreds, deadline);
                hostPath = lease.hostPath();
                mounted = true;
            }
            PythonOutput output;
            try {
                output = runner.run(new SandboxRunRequest(
                        runId, code, files.prefix(userId, runId), workspacePrefix, hostPath, workspaceCreds, uploadCreds));
            } catch (SandboxRunnerNotStoppedException notStopped) {
                runnerConfirmedStopped = false;
                throw notStopped;
            }
            if (mountClient != null) {
                unmountAttempted = true;
                mountClient.unmount(runId, deadline);
            }
            try {
                SandboxResult result = new SandboxResult(output.exitCode(), output.stdout(), output.stderr(),
                        files.list(userId, runId));
                completed = true;
                return result;
            } catch (RuntimeException failure) {
                throw new IllegalStateException("无法获取沙箱文件列表", failure);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("沙箱执行中断", interrupted);
        } finally {
            if (mountClient != null && mounted && !unmountAttempted && runnerConfirmedStopped) {
                boolean interrupted = Thread.interrupted();
                try {
                    mountClient.unmount(runId, deadline);
                } catch (InterruptedException unmountInterrupted) {
                    interrupted = true;
                    LOG.warn("沙箱 {} 工作区卸载中断", runId);
                } catch (RuntimeException failure) {
                    LOG.warn("沙箱 {} 工作区回写或卸载失败", runId);
                } finally {
                    if (interrupted) Thread.currentThread().interrupt();
                }
            }
            if (!completed) {
                boolean interrupted = Thread.interrupted();
                try {
                    files.deleteRun(userId, runId);
                } catch (RuntimeException failure) {
                    LOG.warn("沙箱 {} 文件清理失败", runId);
                } finally {
                    if (interrupted) Thread.currentThread().interrupt();
                }
            }
        }
    }
}
