-- 移除长期记忆表，并同步更新账号软删除级联触发器。
CREATE OR REPLACE FUNCTION soft_delete_business_children() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    CASE TG_TABLE_NAME
        WHEN 'user_account' THEN
            UPDATE user_repository_config SET is_deleted=true WHERE user_id=NEW.user_id AND NOT is_deleted;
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

DROP TABLE IF EXISTS agent_memory;
