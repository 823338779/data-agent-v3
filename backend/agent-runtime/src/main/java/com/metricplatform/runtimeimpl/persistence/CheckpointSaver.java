package com.metricplatform.runtimeimpl.persistence;

import java.util.Map;
import java.util.Optional;

/** 按会话读写完整状态快照，保存时机由 Agent 运行时决定。 */
public interface CheckpointSaver {
    Optional<Checkpoint> getLatest(String sessionId);

    Checkpoint put(String sessionId, String runId, Map<String, Object> state);
}
