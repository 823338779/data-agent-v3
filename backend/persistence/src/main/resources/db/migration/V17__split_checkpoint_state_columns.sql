-- 不转换或清空旧快照。新增列不设默认值，已有 checkpoint 时迁移失败并整体回滚。
ALTER TABLE chat_checkpoint
    ADD COLUMN model_messages jsonb NOT NULL CHECK (jsonb_typeof(model_messages) = 'array'),
    ADD COLUMN workflow_state jsonb NOT NULL CHECK (jsonb_typeof(workflow_state) = 'object'),
    ADD COLUMN business_data jsonb NOT NULL CHECK (jsonb_typeof(business_data) = 'object'),
    DROP COLUMN state_data;
