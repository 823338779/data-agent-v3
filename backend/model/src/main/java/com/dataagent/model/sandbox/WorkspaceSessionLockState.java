package com.dataagent.model.sandbox;

/** 宿主机挂载服务上单个会话工作区的锁定状态。 */
public enum WorkspaceSessionLockState {
    FREE,
    ACTIVE,
    RECOVERY_REQUIRED
}
