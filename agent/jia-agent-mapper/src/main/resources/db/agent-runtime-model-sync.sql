-- Session-bound observations only, never a source for dispatch or billing.
ALTER TABLE agent_runtime ADD COLUMN model_sync_installation VARCHAR(100),
    ADD COLUMN model_sync_generation BIGINT,
    ADD COLUMN model_sync_revision BIGINT,
    ADD COLUMN model_sync_status VARCHAR(20);
