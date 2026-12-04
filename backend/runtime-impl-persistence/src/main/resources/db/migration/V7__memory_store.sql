-- 接管 DatabaseStore 使用的长期记忆表，保留已有记忆及其索引键。
CREATE TABLE IF NOT EXISTS spring_ai_store (
    pk_id bigserial PRIMARY KEY,
    id text NOT NULL,
    id_hash char(64) NOT NULL UNIQUE,
    namespace text,
    key_name varchar(500),
    value_json text,
    created_at timestamp,
    updated_at timestamp
);
