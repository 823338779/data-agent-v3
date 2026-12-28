CREATE TABLE user_ods_data_source (
    id uuid PRIMARY KEY,
    user_id uuid NOT NULL REFERENCES user_account(user_id),
    name text NOT NULL,
    host text NOT NULL,
    port integer NOT NULL CHECK (port BETWEEN 1 AND 65535),
    schema_name text NOT NULL,
    username text NOT NULL,
    password_ciphertext text,
    config_version bigint NOT NULL DEFAULT 1,
    scope_version bigint NOT NULL DEFAULT 1,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    is_deleted boolean NOT NULL DEFAULT false,
    deleted_at timestamptz,
    UNIQUE (user_id,id),
    CHECK (is_deleted = (deleted_at IS NOT NULL)),
    CHECK (is_deleted = (password_ciphertext IS NULL))
);
CREATE UNIQUE INDEX user_ods_source_name ON user_ods_data_source(user_id, name) WHERE NOT is_deleted;
CREATE TRIGGER maintain_ods_record_times BEFORE UPDATE ON user_ods_data_source
    FOR EACH ROW EXECUTE FUNCTION maintain_business_record_times();

ALTER TABLE chat_session ADD COLUMN ods_source_id uuid, ADD COLUMN ods_scope_version bigint,
    ADD CHECK ((ods_source_id IS NULL) = (ods_scope_version IS NULL)),
    ADD FOREIGN KEY (user_id, ods_source_id) REFERENCES user_ods_data_source(user_id, id);

CREATE FUNCTION delete_account_ods_sources() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    UPDATE user_ods_data_source SET is_deleted=true, password_ciphertext=NULL, config_version=config_version+1
    WHERE user_id=NEW.user_id AND NOT is_deleted;
    RETURN NULL;
END;
$$;

CREATE TRIGGER delete_account_ods AFTER UPDATE OF is_deleted ON user_account
    FOR EACH ROW WHEN (NEW.is_deleted AND NOT OLD.is_deleted)
    EXECUTE FUNCTION delete_account_ods_sources();
