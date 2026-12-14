-- Apply explicitly alongside task-scheduled-work-v1. Never store recipients in scheduler keys.
CREATE TABLE agent_tool_schedule (
  id CHAR(36) PRIMARY KEY,
  tenant_id VARCHAR(64) NOT NULL, client_id VARCHAR(64) NOT NULL, owner_jiacn VARCHAR(64) NOT NULL,
  agent_id VARCHAR(128) NOT NULL, creation_hash CHAR(64) NOT NULL,
  payer VARCHAR(100) NOT NULL, tool_code CHAR(24) NOT NULL, publication_sha CHAR(64) NOT NULL,
  persona_code VARCHAR(128) NOT NULL, tool_title VARCHAR(80) NOT NULL, input_label VARCHAR(80) NOT NULL,
  delivery VARCHAR(1200) NOT NULL, task_id VARCHAR(100),
  revision BIGINT NOT NULL DEFAULT 1, tool_input VARCHAR(200) NOT NULL, period VARCHAR(10) NOT NULL,
  end_date CHAR(10) NOT NULL, result_skill VARCHAR(64), tool_parameters JSON,
  state VARCHAR(10) NOT NULL, next_at BIGINT, last_at BIGINT, outcome VARCHAR(16),
  rule_json JSON, completed BIGINT NOT NULL DEFAULT 0, previous_at BIGINT,
  created_at BIGINT NOT NULL,
  INDEX tool_schedule_owner (tenant_id,client_id,owner_jiacn,created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
