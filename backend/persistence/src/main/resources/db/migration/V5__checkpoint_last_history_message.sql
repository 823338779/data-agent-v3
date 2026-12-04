ALTER TABLE chat_checkpoint ADD COLUMN last_history_message jsonb;

-- 从旧事件迁移的游标可能是快照事件的序号，取边界内最后一条原始消息。
UPDATE chat_checkpoint c
SET last_history_message = (
    SELECT jsonb_build_object(
        'id', m.id, 'seq', m.seq, 'type', m.event_type, 'messageType', m.message_type,
        'text', m.message_content, 'payload', m.payload::jsonb, 'metadata', m.metadata::jsonb
    )
    FROM ai_session_event m
    WHERE m.session_id = c.session_id AND m.seq <= c.history_seq AND m.message_type IS NOT NULL
    ORDER BY m.seq DESC LIMIT 1
);

ALTER TABLE chat_checkpoint ALTER COLUMN last_history_message SET NOT NULL;
COMMENT ON COLUMN chat_checkpoint.last_history_message IS '快照覆盖的最后一条原始历史消息，包含事件 ID、序号和完整消息内容';
