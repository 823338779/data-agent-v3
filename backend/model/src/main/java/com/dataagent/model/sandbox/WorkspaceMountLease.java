package com.dataagent.model.sandbox;

import java.util.UUID;

/** 宿主机挂载服务返回的会话工作区挂载租约。 */
public record WorkspaceMountLease(UUID runId, String hostPath) {
}
