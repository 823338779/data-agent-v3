-- 旧记忆时间与历史消息一样，以 UTC 写入无时区列。
ALTER TABLE agent_memory
    ALTER COLUMN created_at TYPE timestamptz USING created_at AT TIME ZONE 'UTC',
    ALTER COLUMN updated_at TYPE timestamptz USING updated_at AT TIME ZONE 'UTC';

ALTER TABLE chat_message ADD COLUMN created_at timestamptz, ADD COLUMN updated_at timestamptz;
UPDATE chat_message SET created_at = "timestamp" AT TIME ZONE 'UTC', updated_at = "timestamp" AT TIME ZONE 'UTC';
ALTER TABLE chat_run ADD COLUMN created_at timestamptz, ADD COLUMN updated_at timestamptz;
UPDATE chat_run SET created_at = started_at, updated_at = COALESCE(finished_at, started_at);
ALTER TABLE chat_checkpoint ADD COLUMN updated_at timestamptz;
UPDATE chat_checkpoint SET updated_at = created_at;
ALTER TABLE user_repository_config ADD COLUMN created_at timestamptz;
UPDATE user_repository_config c SET created_at = a.created_at FROM user_account a WHERE a.user_id = c.user_id;
ALTER TABLE git_change_set ADD COLUMN created_at timestamptz;
UPDATE git_change_set SET created_at = updated_at;
ALTER TABLE git_file_change ADD COLUMN created_at timestamptz, ADD COLUMN updated_at timestamptz;
UPDATE git_file_change f SET created_at = g.created_at, updated_at = g.updated_at
FROM git_change_set g WHERE (g.user_id, g.session_id) = (f.user_id, f.session_id);
UPDATE agent_memory SET created_at = COALESCE(created_at, updated_at, CURRENT_TIMESTAMP),
                        updated_at = COALESCE(updated_at, created_at, CURRENT_TIMESTAMP)
WHERE created_at IS NULL OR updated_at IS NULL;

CREATE FUNCTION maintain_business_record_times() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.is_deleted AND NOT OLD.is_deleted THEN
        NEW.deleted_at := CURRENT_TIMESTAMP;
    ELSIF NOT NEW.is_deleted THEN
        NEW.deleted_at := NULL;
    END IF;
    -- 会话列表的 updated_at 表示最近运行活动，单独改标题不改变排序。
    IF TG_TABLE_NAME <> 'chat_session' OR NEW.is_deleted <> OLD.is_deleted THEN
        NEW.updated_at := CURRENT_TIMESTAMP;
    END IF;
    RETURN NEW;
END;
$$;

DO $$
DECLARE
    business_table text;
BEGIN
    FOREACH business_table IN ARRAY ARRAY['user_account','user_repository_config','chat_session','chat_run',
        'chat_message','chat_checkpoint','git_change_set','git_file_change','agent_memory']
    LOOP
        EXECUTE format('ALTER TABLE %I
            ALTER COLUMN created_at SET DEFAULT CURRENT_TIMESTAMP, ALTER COLUMN created_at SET NOT NULL,
            ALTER COLUMN updated_at SET DEFAULT CURRENT_TIMESTAMP, ALTER COLUMN updated_at SET NOT NULL,
            ADD COLUMN is_deleted boolean NOT NULL DEFAULT false, ADD COLUMN deleted_at timestamptz,
            ADD CHECK (is_deleted = (deleted_at IS NOT NULL))', business_table);
        EXECUTE format('CREATE TRIGGER maintain_record_times BEFORE UPDATE ON %I
            FOR EACH ROW EXECUTE FUNCTION maintain_business_record_times()', business_table);
    END LOOP;
END;
$$;

-- 旧明细保留原序号；唯一性只约束同一草稿当前可见的明细。
ALTER TABLE git_file_change DROP CONSTRAINT git_file_change_pkey,
    ADD COLUMN file_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY;
CREATE UNIQUE INDEX git_file_change_active_sequence ON git_file_change(session_id, file_sequence) WHERE NOT is_deleted;
DROP INDEX chat_run_one_active;
CREATE UNIQUE INDEX chat_run_one_active ON chat_run(session_id) WHERE status='RUNNING' AND NOT is_deleted;

CREATE FUNCTION soft_delete_business_children() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    CASE TG_TABLE_NAME
        WHEN 'user_account' THEN
            UPDATE user_repository_config SET is_deleted=true WHERE user_id=NEW.user_id AND NOT is_deleted;
            UPDATE agent_memory SET is_deleted=true WHERE user_id=NEW.user_id AND NOT is_deleted;
            UPDATE chat_session SET is_deleted=true WHERE user_id=NEW.user_id AND NOT is_deleted;
        WHEN 'chat_session' THEN
            UPDATE chat_run SET is_deleted=true WHERE user_id=NEW.user_id AND session_id=NEW.session_id AND NOT is_deleted;
            UPDATE git_change_set SET is_deleted=true WHERE user_id=NEW.user_id AND session_id=NEW.session_id AND NOT is_deleted;
            UPDATE chat_message SET is_deleted=true WHERE user_id=NEW.user_id AND session_id=NEW.session_id AND run_id IS NULL AND NOT is_deleted;
        WHEN 'chat_run' THEN
            UPDATE chat_message SET is_deleted=true WHERE user_id=NEW.user_id AND run_id=NEW.run_id AND NOT is_deleted;
            UPDATE chat_checkpoint SET is_deleted=true WHERE user_id=NEW.user_id AND run_id=NEW.run_id AND NOT is_deleted;
        WHEN 'git_change_set' THEN
            UPDATE git_file_change SET is_deleted=true WHERE user_id=NEW.user_id AND session_id=NEW.session_id AND NOT is_deleted;
    END CASE;
    RETURN NULL;
END;
$$;

DO $$
DECLARE
    parent_table text;
BEGIN
    FOREACH parent_table IN ARRAY ARRAY['user_account','chat_session','chat_run','git_change_set']
    LOOP
        EXECUTE format('CREATE TRIGGER soft_delete_children AFTER UPDATE OF is_deleted ON %I
            FOR EACH ROW WHEN (NEW.is_deleted AND NOT OLD.is_deleted)
            EXECUTE FUNCTION soft_delete_business_children()', parent_table);
    END LOOP;
END;
$$;
