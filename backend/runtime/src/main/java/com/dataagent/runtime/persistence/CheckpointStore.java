package com.dataagent.runtime.persistence;

import com.dataagent.model.persistence.CheckpointState;
import com.dataagent.model.persistence.Checkpoint;

import java.util.UUID;
import java.util.Optional;

/** 按会话读写完整状态快照，保存时机由 Agent 运行时决定。 */
public interface CheckpointStore {
    /** 查询指定账号和会话下最新的一份状态快照（不区分是否完成）。 */
    Optional<Checkpoint> getLatest(UUID userId, String sessionId);

    /** 查询指定账号和会话下最近一次成功完成运行所保存的状态快照。 */
    Optional<Checkpoint> getLatestCompleted(UUID userId, String sessionId);

    /** 为指定运行持久化一份新的状态快照并返回保存后的元数据记录。 */
    Checkpoint put(UUID userId, String sessionId, String runId, CheckpointState state);
}
