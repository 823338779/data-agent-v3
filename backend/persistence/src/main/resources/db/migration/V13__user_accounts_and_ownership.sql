-- 只在当前迁移事务内传递哈希，校验失败的 SQL 和错误消息不包含凭据值。
SET LOCAL agent.bootstrap_admin_password_hash = '${bootstrapAdminPasswordHash}';
DO $$
BEGIN
    IF current_setting('agent.bootstrap_admin_password_hash') !~ '^\$2[aby]\$(0[4-9]|[12][0-9]|3[01])\$[./A-Za-z0-9]{53}$' THEN
        RAISE EXCEPTION 'bootstrapAdminPasswordHash 必须提供有效的 BCrypt 哈希';
    END IF;
END $$;

CREATE TABLE user_account (
    user_id uuid PRIMARY KEY,
    username varchar(64) NOT NULL UNIQUE,
    password_hash varchar(255) NOT NULL,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE user_repository_config (
    user_id uuid PRIMARY KEY REFERENCES user_account(user_id),
    metric_store_repository text,
    gitea_token_ciphertext text,
    config_version bigint NOT NULL DEFAULT 0,
    updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
);

INSERT INTO user_account(user_id, username, password_hash)
VALUES ('00000000-0000-0000-0000-000000000001', 'admin', current_setting('agent.bootstrap_admin_password_hash'));

-- 保留未完成草稿的仓库绑定；凭据由部署时独立加密配置。
DO $$
BEGIN
    IF (SELECT count(DISTINCT repository) FROM git_change_set WHERE status IN ('DRAFT', 'SUBMITTING')) > 1 THEN
        RAISE EXCEPTION '未完成修改集分属多个仓库，请先核对提交结果并处理草稿再迁移账号';
    END IF;
END $$;

INSERT INTO user_repository_config(user_id, metric_store_repository)
SELECT '00000000-0000-0000-0000-000000000001', min(repository)
FROM git_change_set WHERE status IN ('DRAFT', 'SUBMITTING');

-- 旧数据统一归初始账号；之后写入必须明确指定身份，不设置默认用户。
DO $$
DECLARE
    business_table text;
    relation record;
BEGIN
    FOREACH business_table IN ARRAY ARRAY['chat_session', 'chat_run', 'chat_message', 'ai_session',
        'ai_session_index', 'ai_session_event', 'chat_checkpoint', 'git_change_set', 'git_file_change', 'agent_memory']
    LOOP
        EXECUTE format('ALTER TABLE %I ADD COLUMN user_id uuid', business_table);
        EXECUTE format('UPDATE %I SET user_id = %L::uuid', business_table, '00000000-0000-0000-0000-000000000001');
        EXECUTE format('ALTER TABLE %I ALTER COLUMN user_id SET NOT NULL', business_table);
        -- 用包含用户归属的外键替代旧单列外键；不删除不一致的历史记录。
        FOR relation IN SELECT conname FROM pg_constraint WHERE conrelid = business_table::regclass AND contype = 'f'
        LOOP
            EXECUTE format('ALTER TABLE %I DROP CONSTRAINT %I', business_table, relation.conname);
        END LOOP;
        EXECUTE format('ALTER TABLE %I ADD FOREIGN KEY (user_id) REFERENCES user_account(user_id)', business_table);
    END LOOP;
END $$;

ALTER TABLE chat_session ADD UNIQUE(user_id, session_id);
ALTER TABLE chat_run
    ADD UNIQUE(user_id, run_id),
    ADD UNIQUE(user_id, session_id, run_id),
    ADD FOREIGN KEY(user_id, session_id) REFERENCES chat_session(user_id, session_id) ON DELETE CASCADE;
ALTER TABLE chat_message
    ADD UNIQUE(user_id, run_id, message_seq),
    ADD FOREIGN KEY(user_id, run_id) REFERENCES chat_run(user_id, run_id) ON DELETE CASCADE,
    ADD FOREIGN KEY(user_id, run_id, assistant_seq) REFERENCES chat_message(user_id, run_id, message_seq);
ALTER TABLE ai_session
    ADD UNIQUE(user_id, id),
    ADD FOREIGN KEY(user_id, id) REFERENCES chat_session(user_id, session_id) ON DELETE CASCADE;
ALTER TABLE ai_session_index
    ADD FOREIGN KEY(user_id, session_id) REFERENCES ai_session(user_id, id) ON DELETE CASCADE;
ALTER TABLE ai_session_event
    ADD COLUMN run_id varchar(36) GENERATED ALWAYS AS (metadata::jsonb ->> 'runId') STORED,
    ADD CHECK(message_type IS NULL OR run_id IS NOT NULL),
    ADD UNIQUE(user_id, session_id, chat_message_position),
    ADD FOREIGN KEY(user_id, session_id) REFERENCES ai_session(user_id, id) ON DELETE CASCADE,
    ADD FOREIGN KEY(user_id, session_id, run_id) REFERENCES chat_run(user_id, session_id, run_id) ON DELETE CASCADE,
    ADD FOREIGN KEY(user_id, session_id, chat_request_position)
        REFERENCES ai_session_event(user_id, session_id, chat_message_position);
ALTER TABLE chat_checkpoint
    ADD FOREIGN KEY(user_id, session_id, run_id) REFERENCES chat_run(user_id, session_id, run_id) ON DELETE CASCADE;
ALTER TABLE git_change_set
    ADD UNIQUE(user_id, session_id),
    ADD FOREIGN KEY(user_id, session_id) REFERENCES chat_session(user_id, session_id) ON DELETE CASCADE;
ALTER TABLE git_file_change
    ADD FOREIGN KEY(user_id, session_id) REFERENCES git_change_set(user_id, session_id) ON DELETE CASCADE;
ALTER TABLE agent_memory DROP CONSTRAINT spring_ai_store_id_hash_key;
ALTER TABLE agent_memory ADD UNIQUE(user_id, id_hash);

DROP INDEX chat_session_recent;
CREATE INDEX chat_session_recent ON chat_session(user_id, updated_at DESC, session_id);
DROP INDEX chat_run_history;
CREATE INDEX chat_run_history ON chat_run(user_id, session_id, run_no);
CREATE INDEX chat_run_user_active ON chat_run(user_id, session_id) WHERE status = 'RUNNING';
DROP INDEX idx_ai_session_event_session_seq;
CREATE INDEX idx_ai_session_event_session_seq ON ai_session_event(user_id, session_id, seq);
DROP INDEX idx_ai_session_event_session_type_seq;
CREATE INDEX idx_ai_session_event_session_type_seq ON ai_session_event(user_id, session_id, event_type, seq);
DROP INDEX chat_checkpoint_latest;
CREATE INDEX chat_checkpoint_latest ON chat_checkpoint(user_id, session_id, checkpoint_id DESC);
CREATE INDEX git_change_set_user_status ON git_change_set(user_id, status);
CREATE INDEX git_file_change_user_sequence ON git_file_change(user_id, session_id, file_sequence);
