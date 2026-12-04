CREATE TABLE chat_checkpoint (
    checkpoint_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    session_id varchar(100) NOT NULL REFERENCES chat_session (session_id) ON DELETE CASCADE,
    run_id varchar(36) NOT NULL REFERENCES chat_run (run_id) ON DELETE CASCADE,
    history_seq bigint NOT NULL,
    state_data jsonb NOT NULL,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX chat_checkpoint_latest ON chat_checkpoint (session_id, checkpoint_id DESC);
CREATE INDEX chat_checkpoint_run ON chat_checkpoint (run_id);
COMMENT ON COLUMN chat_checkpoint.history_seq IS '原始历史的恢复边界，只回放大于该序号的消息';
COMMENT ON COLUMN chat_checkpoint.state_data IS '压缩后的工作状态，messages 按模型输入顺序保存';

-- 旧快照的事件序号已经是有效的恢复边界。按原顺序迁移，保留所有版本。
WITH legacy_checkpoints AS (
    DELETE FROM ai_session_event WHERE event_type = 'CONTEXT_CHECKPOINT'
    RETURNING session_id, metadata, seq, payload, "timestamp"
)
INSERT INTO chat_checkpoint (session_id, run_id, history_seq, state_data, created_at)
SELECT session_id, metadata::jsonb ->> 'runId', seq, payload::jsonb, "timestamp" AT TIME ZONE 'UTC'
FROM legacy_checkpoints ORDER BY seq;
