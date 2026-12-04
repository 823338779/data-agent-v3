ALTER TABLE chat_session RENAME COLUMN thread_id TO session_id;
ALTER TABLE chat_run RENAME COLUMN thread_id TO session_id;
ALTER TABLE chat_run RENAME CONSTRAINT chat_run_thread_id_fkey TO chat_run_session_id_fkey;
