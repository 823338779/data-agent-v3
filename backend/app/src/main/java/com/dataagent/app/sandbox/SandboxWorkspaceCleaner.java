package com.dataagent.app.sandbox;

import com.dataagent.model.account.AccountException;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** 删除空闲会话前同步清空 MinIO 会话工作区（无新表同步清理）。 */
@Component
@RequiredArgsConstructor
public class SandboxWorkspaceCleaner {
    private static final Logger LOG = LoggerFactory.getLogger(SandboxWorkspaceCleaner.class);
    private final SandboxFileStore fileStore;

    public void cleanBeforeSessionDelete(UUID userId, String sessionId) {
        try {
            fileStore.deleteWorkspace(userId, sessionId);
        } catch (RuntimeException failure) {
            LOG.warn("清理会话工作区失败 user={} session={}", userId, sessionId, failure);
            throw new AccountException(503, "WORKSPACE_CLEANUP_FAILED", "会话工作区清理失败，请稍后重试");
        }
    }
}
