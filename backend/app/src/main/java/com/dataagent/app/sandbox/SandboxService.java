package com.dataagent.app.sandbox;

import com.dataagent.model.sandbox.PythonOutput;
import com.dataagent.model.sandbox.SandboxResult;
import com.dataagent.sandbox.PythonJobRunner;
import com.dataagent.tool.sandbox.SandboxExecutor;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.UUID;

@Component
@ConditionalOnProperty(prefix = "app.sandbox", name = "enabled", havingValue = "true")
@RequiredArgsConstructor
public class SandboxService implements SandboxExecutor {
    private static final Logger LOG = LoggerFactory.getLogger(SandboxService.class);
    private final PythonJobRunner runner;
    private final SandboxFileStore files;

    @Override
    public SandboxResult execute(UUID userId, String code) {
        UUID runId = UUID.randomUUID();
        boolean completed = false;
        try {
            PythonOutput output = runner.run(runId, code, files.prefix(userId, runId));
            try {
                SandboxResult result = new SandboxResult(output.exitCode(), output.stdout(), output.stderr(),
                        files.list(userId, runId));
                completed = true;
                return result;
            } catch (RuntimeException failure) {
                throw new IllegalStateException("无法获取沙箱文件列表", failure);
            }
        } finally {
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
