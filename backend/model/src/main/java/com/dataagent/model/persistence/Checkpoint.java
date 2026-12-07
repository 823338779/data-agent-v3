package com.dataagent.model.persistence;

import java.time.Instant;

/** 一次成功 Agent 调用提交的完整工作状态。 */
public record Checkpoint(long checkpointId, String sessionId, String runId,
        CheckpointState state, Instant createdAt) {}
