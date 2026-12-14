-- New or explicitly rescheduled plans only. Never backfill or replay legacy task_item rows.
CREATE TABLE task_plan_cursor (
  tenant_id VARCHAR(50) NOT NULL, client_id VARCHAR(50) NOT NULL,
  plan_id BIGINT NOT NULL, owner_jiacn VARCHAR(32) NOT NULL,
  next_at BIGINT NOT NULL,
  PRIMARY KEY (tenant_id,client_id,plan_id),
  INDEX plan_window (tenant_id,client_id,owner_jiacn,next_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
