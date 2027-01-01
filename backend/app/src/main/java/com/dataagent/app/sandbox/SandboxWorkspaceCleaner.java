package com.dataagent.app.sandbox;

import com.dataagent.model.account.AccountException;
import com.dataagent.model.sandbox.WorkspaceSessionLockState;
import com.dataagent.sandbox.WorkspaceMountClient;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** 删除空闲会话前同步校验挂载锁（若启用了宿主机挂载服务）并清空 MinIO 会话工作区。 */
@Component
@ConditionalOnProperty(prefix = "app.sandbox", name = "enabled", havingValue = "true")
@RequiredArgsConstructor
public class SandboxWorkspaceCleaner {
    private static final Logger LOG = LoggerFactory.getLogger(SandboxWorkspaceCleaner.class);
    private final ObjectProvider<WorkspaceMountClient> mountClientProvider;
    private final SandboxFileStore fileStore;

    public void cleanBeforeSessionDelete(UUID userId, String sessionId) {
        WorkspaceMountClient mountClient = mountClientProvider.getIfAvailable();
        if (mountClient != null) {
            WorkspaceSessionLockState lockState;
            try {
                lockState = mountClient.sessionStatus(userId, sessionId);
            } catch (RuntimeException failure) {
                LOG.warn("查询会话工作区挂载状态失败 user={} session={}", userId, sessionId, failure);
                throw new AccountException(503, "WORKSPACE_CLEANUP_FAILED", "无法确认会话工作区挂载状态，请稍后重试");
            }
            if (lockState != WorkspaceSessionLockState.FREE) {
                throw new AccountException(409, "WORKSPACE_LOCKED", "会话工作区正在使用或存在待恢复缓存，请先完成处理后再删除");
            }
        }
        try {
            fileStore.deleteWorkspace(userId, sessionId);
        } catch (RuntimeException failure) {
            LOG.warn("清理会话工作区失败 user={} session={}", userId, sessionId, failure);
            throw new AccountException(503, "WORKSPACE_CLEANUP_FAILED", "会话工作区清理失败，请稍后重试");
        }
    }
}
