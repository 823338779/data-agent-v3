CREATE TABLE export_jobs (
    id uuid PRIMARY KEY,
    user_id uuid NOT NULL,
    session_id varchar(100) NOT NULL,
    tool_call_id varchar(128),
    status varchar(32) NOT NULL CHECK (status IN ('PENDING','EXPORTING_DATA','FORMATTING','SUCCEEDED','FAILED','EXPIRED')),
    source_type varchar(16) NOT NULL CHECK (source_type IN ('SQL','METRIC')),
    environment_id uuid NOT NULL,
    build_id uuid NOT NULL,
    fetch_mode varchar(16) NOT NULL CHECK (fetch_mode IN ('SINGLE','KEYSET','PARTITION')),
    query_payload_json jsonb NOT NULL,
    format_script text NOT NULL,
    file_name varchar(255) NOT NULL,
    raw_prefix varchar(512),
    format_script_key varchar(512),
    k8s_job_name varchar(128),
    output_object_key varchar(512),
    exported_row_count bigint,
    row_count bigint,
    file_size_bytes bigint,
    part_count integer,
    error_message text,
    lease_owner varchar(128),
    lease_until timestamptz,
    expires_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    is_deleted boolean NOT NULL DEFAULT false,
    deleted_at timestamptz,
    CHECK (is_deleted = (deleted_at IS NOT NULL))
);

CREATE INDEX idx_export_jobs_owner_session ON export_jobs(user_id, session_id) WHERE NOT is_deleted;
CREATE INDEX idx_export_jobs_active_lease ON export_jobs(status, lease_until)
    WHERE status IN ('PENDING','EXPORTING_DATA','FORMATTING') AND NOT is_deleted;
CREATE INDEX idx_export_jobs_expiration ON export_jobs(expires_at)
    WHERE status = 'SUCCEEDED' AND NOT is_deleted;

CREATE TRIGGER maintain_export_jobs_record_times BEFORE UPDATE ON export_jobs
    FOR EACH ROW EXECUTE FUNCTION maintain_business_record_times();
