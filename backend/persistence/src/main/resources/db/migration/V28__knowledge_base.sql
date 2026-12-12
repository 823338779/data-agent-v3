CREATE TABLE knowledge_bases (
    id uuid PRIMARY KEY,
    user_id uuid NOT NULL,
    name varchar(120) NOT NULL,
    description text NOT NULL DEFAULT '',
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    is_deleted boolean NOT NULL DEFAULT false,
    deleted_at timestamptz,
    CHECK (is_deleted = (deleted_at IS NOT NULL))
);

CREATE UNIQUE INDEX uq_knowledge_bases_user_name
    ON knowledge_bases(user_id, lower(name))
    WHERE NOT is_deleted;

CREATE INDEX idx_knowledge_bases_owner
    ON knowledge_bases(user_id, updated_at DESC)
    WHERE NOT is_deleted;

CREATE TRIGGER maintain_knowledge_bases_record_times
    BEFORE UPDATE ON knowledge_bases
    FOR EACH ROW EXECUTE FUNCTION maintain_business_record_times();

CREATE TABLE knowledge_documents (
    id uuid PRIMARY KEY,
    user_id uuid NOT NULL,
    knowledge_base_id uuid NOT NULL REFERENCES knowledge_bases(id),
    title varchar(200) NOT NULL,
    content text NOT NULL,
    content_hash varchar(64) NOT NULL,
    index_status varchar(16) NOT NULL CHECK (index_status IN ('PENDING','INDEXED','FAILED')),
    chunk_count integer NOT NULL DEFAULT 0,
    index_error text,
    indexed_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    is_deleted boolean NOT NULL DEFAULT false,
    deleted_at timestamptz,
    CHECK (is_deleted = (deleted_at IS NOT NULL))
);

CREATE INDEX idx_knowledge_documents_owner_kb
    ON knowledge_documents(user_id, knowledge_base_id, updated_at DESC)
    WHERE NOT is_deleted;

CREATE TRIGGER maintain_knowledge_documents_record_times
    BEFORE UPDATE ON knowledge_documents
    FOR EACH ROW EXECUTE FUNCTION maintain_business_record_times();
