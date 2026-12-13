CREATE TABLE user_memory (
    id uuid PRIMARY KEY,
    user_id uuid NOT NULL REFERENCES user_account(user_id),
    content text NOT NULL CHECK (content ~ '[^[:space:]]'),
    tags jsonb NOT NULL CHECK (
        jsonb_typeof(tags) = 'array' AND jsonb_array_length(tags) > 0
        AND NOT jsonb_path_exists(tags, '$[*] ? (@.type() != "string" || @ like_regex "^\\s*$")')
    ),
    version bigint NOT NULL DEFAULT 1,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    is_deleted boolean NOT NULL DEFAULT false,
    deleted_at timestamptz,
    CHECK (is_deleted = (deleted_at IS NOT NULL))
);

CREATE INDEX user_memory_active_owner ON user_memory(user_id, updated_at DESC, id) WHERE NOT is_deleted;

CREATE TRIGGER maintain_user_memory_record_times
    BEFORE UPDATE ON user_memory
    FOR EACH ROW EXECUTE FUNCTION maintain_business_record_times();

-- 记忆属于账号，删除单个会话时保留。
CREATE OR REPLACE FUNCTION soft_delete_business_children() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    CASE TG_TABLE_NAME
        WHEN 'user_account' THEN
            UPDATE user_memory SET is_deleted=true, version=version+1 WHERE user_id=NEW.user_id AND NOT is_deleted;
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
