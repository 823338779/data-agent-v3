-- 切换前清空旧会话数据，checkpoint 统一保存成功调用的完整状态。
ALTER TABLE chat_checkpoint
    DROP CONSTRAINT chat_checkpoint_check,
    DROP COLUMN start_message_id,
    DROP COLUMN end_message_id,
    DROP COLUMN history_seq,
    ALTER COLUMN state_data SET NOT NULL;

DROP TABLE chat_model_message;

COMMENT ON COLUMN chat_checkpoint.state_data IS '成功调用的完整 Agent 状态，包含 messages 和业务状态';
