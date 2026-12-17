-- Apply after agent-commission-run-v1. Existing tool subscriptions stay with their original handler.
CREATE TABLE agent_commission_plan (
 id CHAR(36) PRIMARY KEY,
 tenant_id VARCHAR(64) NOT NULL, client_id VARCHAR(64) NOT NULL, owner_jiacn VARCHAR(64) NOT NULL,
 payer_user_id VARCHAR(100) NOT NULL, agent_id VARCHAR(100) NOT NULL, binding_sha256 CHAR(64) NOT NULL,
 revision BIGINT NOT NULL, state VARCHAR(16) NOT NULL, pause_reason VARCHAR(40),
 template_json JSON NOT NULL, rule_json JSON NOT NULL, template_sha256 CHAR(64) NOT NULL,
 spend_id CHAR(36) NOT NULL, spend_version BIGINT NOT NULL, next_at BIGINT, completed BIGINT NOT NULL,
 created_at BIGINT NOT NULL, updated_at BIGINT NOT NULL, deleted_at BIGINT,
 KEY plan_owner (tenant_id,client_id,owner_jiacn,state,created_at,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
CREATE TABLE economy_spend_authorization (
 tenant_id VARCHAR(64) NOT NULL, client_id VARCHAR(64) NOT NULL, owner_jiacn VARCHAR(64) NOT NULL,
 id CHAR(36) NOT NULL, version BIGINT NOT NULL, resource_kind VARCHAR(32) NOT NULL, resource_id VARCHAR(100) NOT NULL,
 payer_user_id VARCHAR(100) NOT NULL, scope_sha256 CHAR(64) NOT NULL, currency VARCHAR(8) NOT NULL,
 per_run_wen BIGINT NOT NULL, monthly_wen BIGINT NOT NULL, budget_zone VARCHAR(64) NOT NULL,
 effective_at BIGINT NOT NULL, expires_at BIGINT NOT NULL, confirmed_at BIGINT NOT NULL,
 confirmation_ref CHAR(64) NOT NULL, terminated_at BIGINT, termination_reason VARCHAR(20),
 PRIMARY KEY (tenant_id,client_id,owner_jiacn,id,version),
 UNIQUE KEY spend_resource (tenant_id,client_id,owner_jiacn,resource_kind,resource_id,version)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
CREATE TABLE agent_command_receipt (
 tenant_id VARCHAR(64) NOT NULL, client_id VARCHAR(64) NOT NULL, owner_jiacn VARCHAR(64) NOT NULL,
 operation VARCHAR(40) NOT NULL, resource VARCHAR(100) NOT NULL, key_hash CHAR(64) NOT NULL,
 input_hash CHAR(64) NOT NULL, result_json JSON NOT NULL, committed_at BIGINT NOT NULL,
 PRIMARY KEY (tenant_id,client_id,owner_jiacn,operation,resource,key_hash)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
ALTER TABLE agent_commission_run
 ADD COLUMN spend_id CHAR(36), ADD COLUMN spend_version BIGINT, ADD COLUMN budget_month INT,
 ADD COLUMN payer_user_id VARCHAR(100), ADD COLUMN quote_id VARCHAR(100), ADD COLUMN amount_wen BIGINT,
 ADD KEY run_budget (tenant_id,client_id,owner_jiacn,plan_kind,plan_id,budget_month,trigger_kind,decision,task_id);
CREATE TABLE chat_action_proposal (
 id CHAR(36) PRIMARY KEY,
 tenant_id VARCHAR(64) NOT NULL, client_id VARCHAR(64) NOT NULL, owner_jiacn VARCHAR(64) NOT NULL,
 actor_id VARCHAR(100) NOT NULL, conversation_id VARCHAR(50) NOT NULL, generation BIGINT NOT NULL,
 message_id VARCHAR(50) NOT NULL, action_kind VARCHAR(40) NOT NULL, source_sha256 CHAR(64) NOT NULL,
 target_ref VARCHAR(100), target_revision VARCHAR(32), version BIGINT NOT NULL, state VARCHAR(24) NOT NULL,
 preview_sha256 CHAR(64), command_sha256 CHAR(64), result_ref VARCHAR(100), expires_at BIGINT NOT NULL,
 UNIQUE KEY proposal_anchor (tenant_id,client_id,owner_jiacn,actor_id,conversation_id,generation,message_id,action_kind)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
