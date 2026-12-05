CREATE TABLE git_change_set (
    session_id varchar(100) PRIMARY KEY REFERENCES chat_session (session_id) ON DELETE CASCADE,
    state_data jsonb NOT NULL,
    updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
);

COMMENT ON TABLE git_change_set IS '会话当前的代码修改集，包含基础版本、草稿文件及提交状态';
