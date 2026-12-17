-- Additive migration before enabling history writes. No inferred or replayed occurrences.
CREATE TABLE agent_commission_run (
  id CHAR(36) NOT NULL PRIMARY KEY,
  tenant_id VARCHAR(64) NOT NULL, client_id VARCHAR(64) NOT NULL, owner_jiacn VARCHAR(64) NOT NULL,
  plan_kind VARCHAR(20) NOT NULL, plan_id CHAR(36) NOT NULL, plan_revision BIGINT NOT NULL,
  trigger_kind VARCHAR(12) NOT NULL, trigger_key VARCHAR(96) NOT NULL,
  scheduled_at BIGINT, covered_until BIGINT, decided_at BIGINT NOT NULL,
  decision VARCHAR(16) NOT NULL, reason VARCHAR(32), task_id VARCHAR(100), parent_run_id CHAR(36),
  snapshot_json JSON NOT NULL, snapshot_sha256 CHAR(64) NOT NULL,
  UNIQUE KEY run_once (tenant_id,client_id,owner_jiacn,plan_kind,plan_id,trigger_key),
  UNIQUE KEY run_task (tenant_id,client_id,owner_jiacn,task_id),
  UNIQUE KEY run_redo (parent_run_id),
  KEY run_page (tenant_id,client_id,owner_jiacn,plan_kind,plan_id,decided_at,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
