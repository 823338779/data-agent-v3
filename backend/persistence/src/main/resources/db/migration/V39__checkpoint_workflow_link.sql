-- 无需兼容旧存量快照：清空旧主快照，同时将存量未终结工作流收口为 INTERRUPTED 以释放 workflow_one_open_per_session 唯一索引。
DELETE FROM chat_checkpoint;

UPDATE workflow_instance
SET status = 'INTERRUPTED',
    version = version + 1
WHERE status IN ('RUNNING', 'WAITING')
  AND NOT is_deleted;

ALTER TABLE chat_checkpoint
    RENAME COLUMN pending_question TO pending_tool_batch;

ALTER TABLE chat_checkpoint
    DROP COLUMN business_data,
    ADD COLUMN workflow_instance_id varchar(36),
    ADD FOREIGN KEY (user_id, session_id, workflow_instance_id)
        REFERENCES workflow_instance(user_id, session_id, instance_id);
