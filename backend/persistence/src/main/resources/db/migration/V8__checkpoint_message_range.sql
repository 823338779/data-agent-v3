CREATE TABLE chat_model_message (
    id varchar(255) PRIMARY KEY,
    run_id varchar(36) NOT NULL REFERENCES chat_run (run_id) ON DELETE CASCADE,
    position integer NOT NULL,
    event_data jsonb NOT NULL,
    UNIQUE (run_id, position)
);

-- 旧快照继续从 state_data 读取，新快照引用最后一次模型窗口中的首尾消息。
ALTER TABLE chat_checkpoint
    ALTER COLUMN state_data DROP NOT NULL,
    ADD COLUMN start_message_id varchar(255) REFERENCES chat_model_message (id),
    ADD COLUMN end_message_id varchar(255) REFERENCES chat_model_message (id),
    ADD CHECK ((state_data IS NOT NULL AND start_message_id IS NULL AND end_message_id IS NULL)
            OR (state_data IS NULL AND start_message_id IS NOT NULL AND end_message_id IS NOT NULL));
