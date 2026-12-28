ALTER TABLE knowledge_documents
    ADD COLUMN source_type text,
    ADD COLUMN external_id text,
    ADD COLUMN source_url text,
    ADD COLUMN read_error text,
    ADD CONSTRAINT knowledge_document_source_complete CHECK (
        (source_type IS NULL AND external_id IS NULL AND source_url IS NULL AND read_error IS NULL)
        OR (source_type IS NOT NULL AND external_id IS NOT NULL AND source_url IS NOT NULL)
    );

-- 回填来源和记录读取错误不改变文档更新时间。
DROP TRIGGER maintain_knowledge_documents_record_times ON knowledge_documents;

UPDATE knowledge_documents d
SET source_type = s.source_type, external_id = s.external_id,
    source_url = s.source_url, read_error = s.read_error
FROM knowledge_document_sources s
WHERE d.id = s.document_id;

CREATE TRIGGER maintain_knowledge_documents_record_times
    BEFORE UPDATE OF title, content, content_hash, index_status, chunk_count, index_error,
        indexed_at, is_deleted, deleted_at ON knowledge_documents
    FOR EACH ROW EXECUTE FUNCTION maintain_business_record_times();

CREATE UNIQUE INDEX uq_knowledge_documents_active_source
    ON knowledge_documents (knowledge_base_id, source_type, external_id)
    WHERE NOT is_deleted AND source_type IS NOT NULL;

DROP TABLE knowledge_document_sources;
