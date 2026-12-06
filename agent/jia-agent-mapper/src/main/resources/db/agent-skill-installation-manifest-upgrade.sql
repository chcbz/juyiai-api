-- Existing databases only. Apply once before deploying the API. Never infer execution contracts.
-- Before switching, repair any historical EXECUTABLE or unmanaged installs via skill management.
ALTER TABLE agent_skill_installation ADD COLUMN installed_manifest_sha256 CHAR(64) DEFAULT NULL,
    ADD COLUMN installed_manifest_json LONGTEXT DEFAULT NULL;
