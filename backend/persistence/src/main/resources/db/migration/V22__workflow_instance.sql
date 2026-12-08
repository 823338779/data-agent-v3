CREATE TABLE workflow_instance (
    instance_id varchar(36) PRIMARY KEY,
    user_id uuid NOT NULL,
    session_id varchar(100) NOT NULL,
    definition text NOT NULL,
    definition_version integer NOT NULL,
    owner_run_id varchar(36) NOT NULL,
    version bigint NOT NULL DEFAULT 0,
    status text NOT NULL CHECK (status IN ('RUNNING','WAITING','COMPLETED','FAILED','INTERRUPTED')),
    checkpoint jsonb NOT NULL,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    is_deleted boolean NOT NULL DEFAULT false,
    deleted_at timestamptz,
    CHECK (is_deleted = (deleted_at IS NOT NULL)),
    UNIQUE (user_id,session_id,instance_id),
    FOREIGN KEY (user_id,session_id,owner_run_id) REFERENCES chat_run(user_id,session_id,run_id)
);
CREATE UNIQUE INDEX workflow_one_open_per_session ON workflow_instance(user_id,session_id)
    WHERE status IN ('RUNNING','WAITING') AND NOT is_deleted;
ALTER TABLE chat_run ADD COLUMN workflow_instance_id varchar(36),
    ADD FOREIGN KEY (user_id,session_id,workflow_instance_id)
        REFERENCES workflow_instance(user_id,session_id,instance_id);

CREATE TRIGGER maintain_record_times BEFORE UPDATE ON workflow_instance
    FOR EACH ROW EXECUTE FUNCTION maintain_business_record_times();
CREATE FUNCTION soft_delete_session_workflows() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    UPDATE workflow_instance SET is_deleted=true
        WHERE user_id=NEW.user_id AND session_id=NEW.session_id AND NOT is_deleted;
    RETURN NULL;
END;
$$;
CREATE TRIGGER soft_delete_workflows AFTER UPDATE OF is_deleted ON chat_session
    FOR EACH ROW WHEN (NEW.is_deleted AND NOT OLD.is_deleted)
    EXECUTE FUNCTION soft_delete_session_workflows();
