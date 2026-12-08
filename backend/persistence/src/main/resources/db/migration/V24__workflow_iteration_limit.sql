ALTER TABLE workflow_instance DROP CONSTRAINT workflow_instance_status_check,
    ADD CONSTRAINT workflow_instance_status_check
        CHECK (status IN ('RUNNING','WAITING','COMPLETED','FAILED','INTERRUPTED','ITERATION_LIMIT'));
