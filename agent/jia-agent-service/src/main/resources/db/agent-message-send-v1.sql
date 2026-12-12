-- Only a trusted recipient verification process may provision grants. No grants by default.
CREATE TABLE agent_message_grant (
  id CHAR(36) PRIMARY KEY, tenant_id VARCHAR(50) NOT NULL, client_id VARCHAR(50) NOT NULL,
  owner_jiacn VARCHAR(50) NOT NULL, agent_id VARCHAR(100) NOT NULL, installation_id VARCHAR(128) NOT NULL,
  package_sha CHAR(64) NOT NULL, channel VARCHAR(8) NOT NULL, recipient VARCHAR(64) NOT NULL,
  account VARCHAR(254) NOT NULL, verified_at BIGINT NOT NULL, expires_at BIGINT NOT NULL,
  revoked_at BIGINT, allow_schedule BOOLEAN NOT NULL DEFAULT FALSE, allow_execution BOOLEAN NOT NULL DEFAULT FALSE,
  min_interval_ms BIGINT NOT NULL, next_allowed_at BIGINT NOT NULL DEFAULT 0,
  UNIQUE KEY message_recipient(tenant_id,client_id,owner_jiacn,agent_id,channel,recipient),
  UNIQUE KEY message_account(tenant_id,client_id,owner_jiacn,agent_id,channel,account)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
CREATE TABLE agent_message_receipt (
  operation_sha CHAR(64) PRIMARY KEY, request_sha CHAR(64) NOT NULL, grant_id CHAR(36) NOT NULL,
  outcome VARCHAR(16) NOT NULL, started_at BIGINT NOT NULL, finished_at BIGINT,
  INDEX message_grant_history(grant_id,started_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
