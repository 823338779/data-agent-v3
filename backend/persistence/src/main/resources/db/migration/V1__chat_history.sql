CREATE TABLE chat_session (
    thread_id varchar(100) PRIMARY KEY,
    title text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX chat_session_recent ON chat_session (updated_at DESC, thread_id);

CREATE TABLE chat_run (
    run_id varchar(36) PRIMARY KEY,
    thread_id varchar(100) NOT NULL REFERENCES chat_session (thread_id) ON DELETE CASCADE,
    run_no bigint GENERATED ALWAYS AS IDENTITY UNIQUE,
    status varchar(20) NOT NULL CHECK (
        status IN ('RUNNING', 'COMPLETED', 'FAILED', 'CANCELLED', 'ITERATION_LIMIT', 'INTERRUPTED')),
    note text,
    started_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    finished_at timestamptz
);
CREATE UNIQUE INDEX chat_run_one_active ON chat_run (thread_id) WHERE status = 'RUNNING';
CREATE INDEX chat_run_history ON chat_run (thread_id, run_no);

CREATE TABLE chat_message (
    id varchar(36) PRIMARY KEY,
    run_id varchar(36) NOT NULL REFERENCES chat_run (run_id) ON DELETE CASCADE,
    message_seq integer NOT NULL CHECK (message_seq >= 0),
    role varchar(16) NOT NULL CHECK (role IN ('user', 'assistant', 'tool')),
    content text NOT NULL,
    iteration integer NOT NULL CHECK (iteration >= 0),
    calls_json text,
    assistant_seq integer,
    call_id text,
    tool_name text,
    success boolean,
    duration_ms bigint,
    partial boolean NOT NULL DEFAULT false,
    UNIQUE (run_id, message_seq),
    UNIQUE (run_id, assistant_seq, call_id),
    FOREIGN KEY (run_id, assistant_seq) REFERENCES chat_message (run_id, message_seq),
    CHECK ((role = 'tool' AND assistant_seq IS NOT NULL AND call_id IS NOT NULL
        AND tool_name IS NOT NULL AND success IS NOT NULL AND duration_ms IS NOT NULL)
        OR (role <> 'tool' AND assistant_seq IS NULL AND call_id IS NULL))
);
