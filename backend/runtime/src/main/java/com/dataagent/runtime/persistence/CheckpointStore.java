package com.dataagent.runtime.persistence;

import com.dataagent.model.persistence.CheckpointState;
import com.dataagent.model.persistence.Checkpoint;

import java.util.UUID;
import java.util.Optional;

/** 按会话读写完整状态快照，保存时机由 Agent 运行时决定。 */
public interface CheckpointStore {
    Optional<Checkpoint> getLatest(UUID userId, String sessionId);

    Optional<Checkpoint> getLatestCompleted(UUID userId, String sessionId);

    Checkpoint put(UUID userId, String sessionId, String runId, CheckpointState state);
}
