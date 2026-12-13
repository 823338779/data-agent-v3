CREATE TABLE knowledge_document_sources (
    document_id uuid PRIMARY KEY REFERENCES knowledge_documents(id),
    knowledge_base_id uuid NOT NULL REFERENCES knowledge_bases(id),
    source_type text NOT NULL,
    external_id text NOT NULL,
    source_url text NOT NULL,
    read_error text,
    UNIQUE (knowledge_base_id, source_type, external_id)
);
