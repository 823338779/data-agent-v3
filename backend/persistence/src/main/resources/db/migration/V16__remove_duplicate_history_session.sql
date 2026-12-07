-- 直接关联业务会话，保留账号归属和删除会话时的级联行为。
ALTER TABLE ai_session_event
    DROP CONSTRAINT ai_session_event_user_id_session_id_fkey,
    ADD CONSTRAINT fk_history_event_chat_session
        FOREIGN KEY (user_id, session_id)
        REFERENCES chat_session (user_id, session_id) ON DELETE CASCADE;

-- 不使用 CASCADE：若还有其他对象依赖此表，让迁移失败并回滚。
DROP TABLE ai_session;
