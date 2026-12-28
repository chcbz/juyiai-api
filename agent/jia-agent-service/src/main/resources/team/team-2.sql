CREATE TABLE IF NOT EXISTS agent_team_plan (
 tenant_id VARCHAR(50) NOT NULL,
 client_id VARCHAR(50) NOT NULL,
 owner_jiacn VARCHAR(50) NOT NULL,
 task_id VARCHAR(100) NOT NULL,
 plan_id VARCHAR(100) NOT NULL,
 plan_digest CHAR(64) NOT NULL,
 frozen_json MEDIUMTEXT NOT NULL,
 quote_id VARCHAR(100) NOT NULL,
 expires_at BIGINT NOT NULL,
 created_at BIGINT NOT NULL,
 PRIMARY KEY (tenant_id,client_id,owner_jiacn,task_id,plan_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS agent_team_target (
 tenant_id VARCHAR(50) NOT NULL,
 client_id VARCHAR(50) NOT NULL,
 owner_jiacn VARCHAR(50) NOT NULL,
 task_id VARCHAR(100) NOT NULL,
 plan_id VARCHAR(100) NOT NULL,
 slot VARCHAR(40) NOT NULL,
 agent_id VARCHAR(100) NOT NULL,
 executor_owner_jiacn VARCHAR(50) NOT NULL,
 binding_id BIGINT NOT NULL,
 policy_revision BIGINT NOT NULL,
 target_json TEXT NOT NULL,
 PRIMARY KEY (tenant_id,client_id,owner_jiacn,task_id,plan_id,slot),
 UNIQUE KEY uk_agent (tenant_id,client_id,owner_jiacn,task_id,plan_id,agent_id),
 UNIQUE KEY uk_binding (tenant_id,client_id,owner_jiacn,task_id,plan_id,binding_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS agent_team_run (
 tenant_id VARCHAR(50) NOT NULL,
 client_id VARCHAR(50) NOT NULL,
 owner_jiacn VARCHAR(50) NOT NULL,
 task_id VARCHAR(100) NOT NULL,
 plan_id VARCHAR(100) NOT NULL,
 generation BIGINT NOT NULL,
 assignment_revision BIGINT NOT NULL,
 grant_id VARCHAR(100) NOT NULL,
 grant_version BIGINT NOT NULL,
 control_version BIGINT NOT NULL,
 event_version BIGINT NOT NULL,
 paused BOOLEAN NOT NULL,
 initialized BOOLEAN NOT NULL,
 replacement_enabled BOOLEAN NOT NULL,
 changes_used INT NOT NULL,
 replacement_version BIGINT NOT NULL,
 reserve_transaction_id VARCHAR(100) NOT NULL,
 allocation_revision BIGINT NOT NULL,
 allocation_digest CHAR(64) NOT NULL,
 hold_state VARCHAR(20) NOT NULL,
 blocked_reason VARCHAR(100) NOT NULL,
 next_wake_at BIGINT NOT NULL,
 PRIMARY KEY (tenant_id,client_id,owner_jiacn,task_id),
 KEY ix_wake (tenant_id,client_id,hold_state,next_wake_at,owner_jiacn,task_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS agent_team_node_ref (
 tenant_id VARCHAR(50) NOT NULL,
 client_id VARCHAR(50) NOT NULL,
 owner_jiacn VARCHAR(50) NOT NULL,
 task_id VARCHAR(100) NOT NULL,
 generation BIGINT NOT NULL,
 node_id VARCHAR(40) NOT NULL,
 work_item_id VARCHAR(100) NOT NULL,
 adopted_version VARCHAR(100) NOT NULL,
 reused_from_generation BIGINT NOT NULL,
 PRIMARY KEY (tenant_id,client_id,owner_jiacn,task_id,generation,node_id),
 UNIQUE KEY uk_work (tenant_id,client_id,owner_jiacn,task_id,work_item_id,generation)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS agent_team_operation (
 tenant_id VARCHAR(50) NOT NULL,
 client_id VARCHAR(50) NOT NULL,
 owner_jiacn VARCHAR(50) NOT NULL,
 task_id VARCHAR(100) NOT NULL,
 actor_id VARCHAR(100) NOT NULL,
 action_name VARCHAR(40) NOT NULL,
 idem_key VARCHAR(100) NOT NULL,
 operation_id VARCHAR(100) NOT NULL,
 request_hash CHAR(64) NOT NULL,
 response_json MEDIUMTEXT NOT NULL,
 read_guard_json MEDIUMTEXT NOT NULL,
 created_at BIGINT NOT NULL,
 PRIMARY KEY (tenant_id,client_id,owner_jiacn,task_id,actor_id,action_name,idem_key),
 UNIQUE KEY uk_operation (tenant_id,client_id,owner_jiacn,task_id,operation_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS agent_team_mandate (
 tenant_id VARCHAR(50) NOT NULL,
 client_id VARCHAR(50) NOT NULL,
 owner_jiacn VARCHAR(50) NOT NULL,
 task_id VARCHAR(100) NOT NULL,
 mandate_id VARCHAR(100) NOT NULL,
 mandate_version BIGINT NOT NULL,
 mandate_status VARCHAR(20) NOT NULL,
 active_guard VARCHAR(100) GENERATED ALWAYS AS (CASE WHEN mandate_status='ACTIVE' THEN task_id ELSE NULL END) STORED,
 payer_id VARCHAR(100) NOT NULL,
 scope_digest CHAR(64) NOT NULL,
 request_json MEDIUMTEXT NOT NULL,
 recruit_at BIGINT NOT NULL,
 expires_at BIGINT NOT NULL,
 plan_id VARCHAR(100) NOT NULL,
 operation_id VARCHAR(100) NOT NULL,
 PRIMARY KEY (tenant_id,client_id,owner_jiacn,task_id,mandate_id),
 UNIQUE KEY uk_active (tenant_id,client_id,owner_jiacn,active_guard),
 KEY ix_active (tenant_id,client_id,mandate_status,recruit_at,owner_jiacn,task_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS agent_team_intent (
 tenant_id VARCHAR(50) NOT NULL,
 client_id VARCHAR(50) NOT NULL,
 owner_jiacn VARCHAR(50) NOT NULL,
 task_id VARCHAR(100) NOT NULL,
 plan_id VARCHAR(100) NOT NULL,
 generation BIGINT NOT NULL,
 event_version BIGINT NOT NULL,
 kind VARCHAR(40) NOT NULL,
 ref_id VARCHAR(100) NOT NULL,
 next_wake_at BIGINT NOT NULL,
 completed_at BIGINT DEFAULT NULL,
 PRIMARY KEY (tenant_id,client_id,owner_jiacn,task_id,event_version,kind),
 KEY ix_due (tenant_id,client_id,kind,completed_at,next_wake_at,owner_jiacn,task_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS agent_team_capability (
 tenant_id VARCHAR(50) NOT NULL,
 client_id VARCHAR(50) NOT NULL,
 owner_jiacn VARCHAR(50) NOT NULL,
 agent_id VARCHAR(100) NOT NULL,
 binding_id BIGINT NOT NULL,
 template_id VARCHAR(50) NOT NULL,
 slot VARCHAR(40) NOT NULL,
 capability_revision VARCHAR(100) NOT NULL,
 route_digest CHAR(64) NOT NULL,
 isolated BOOLEAN NOT NULL,
 can_recruit BOOLEAN NOT NULL,
 enabled BOOLEAN NOT NULL,
 quality_score INT NOT NULL,
 queue_depth INT NOT NULL,
 expires_at BIGINT NOT NULL,
 PRIMARY KEY (tenant_id,client_id,owner_jiacn,agent_id,binding_id,template_id,slot)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS agent_team_attempt (
 tenant_id VARCHAR(50) NOT NULL,
 client_id VARCHAR(50) NOT NULL,
 owner_jiacn VARCHAR(50) NOT NULL,
 task_id VARCHAR(100) NOT NULL,
 work_item_id VARCHAR(100) NOT NULL,
 attempt_no INT NOT NULL,
 execution_id VARCHAR(100) NOT NULL,
 run_id VARCHAR(100) NOT NULL,
 generation BIGINT NOT NULL,
 node_id VARCHAR(40) NOT NULL,
 phase VARCHAR(40) NOT NULL,
 active BOOLEAN NOT NULL,
 active_guard VARCHAR(100) GENERATED ALWAYS AS (CASE WHEN active=1 THEN work_item_id ELSE NULL END) STORED,
 version BIGINT NOT NULL,
 binding_json MEDIUMTEXT NOT NULL,
 evidence_json MEDIUMTEXT NOT NULL,
 next_wake_at BIGINT NOT NULL,
 PRIMARY KEY (tenant_id,client_id,owner_jiacn,task_id,work_item_id,attempt_no),
 UNIQUE KEY uk_execution (tenant_id,client_id,execution_id),
 UNIQUE KEY uk_attempt (tenant_id,client_id,owner_jiacn,task_id,active_guard),
 KEY ix_recovery (tenant_id,client_id,phase,next_wake_at,execution_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS agent_team_basis (
 tenant_id VARCHAR(50) NOT NULL,
 client_id VARCHAR(50) NOT NULL,
 owner_jiacn VARCHAR(50) NOT NULL,
 task_id VARCHAR(100) NOT NULL,
 generation BIGINT NOT NULL,
 kind VARCHAR(40) NOT NULL,
 ref_id VARCHAR(100) NOT NULL,
 digest CHAR(64) NOT NULL,
 basis_json MEDIUMTEXT NOT NULL,
 created_at BIGINT NOT NULL,
 delivery_guard VARCHAR(100) GENERATED ALWAYS AS (CASE WHEN kind='DELIVERY' THEN ref_id ELSE NULL END) STORED,
 final_guard BIGINT GENERATED ALWAYS AS (CASE WHEN kind='DELIVERY' THEN generation ELSE NULL END) STORED,
 PRIMARY KEY (tenant_id,client_id,owner_jiacn,task_id,generation,kind,ref_id),
 UNIQUE KEY uk_delivery (tenant_id,client_id,owner_jiacn,task_id,delivery_guard),
 UNIQUE KEY uk_generation (tenant_id,client_id,owner_jiacn,task_id,final_guard)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS agent_team_supply_receipt (
 tenant_id VARCHAR(50) NOT NULL,
 client_id VARCHAR(50) NOT NULL,
 owner_jiacn VARCHAR(50) NOT NULL,
 idem_key VARCHAR(100) NOT NULL,
 request_hash CHAR(64) NOT NULL,
 agent_id VARCHAR(100) NOT NULL,
 binding_id BIGINT NOT NULL,
 approval_id VARCHAR(100) NOT NULL,
 approval_digest CHAR(64) NOT NULL,
 approval_json TEXT NOT NULL,
 fee_bps INT NOT NULL,
 template_id VARCHAR(50) NOT NULL,
 slot VARCHAR(40) NOT NULL,
 offer_id VARCHAR(100) NOT NULL,
 revision_no BIGINT NOT NULL,
 accepted BOOLEAN NOT NULL,
 created_at BIGINT NOT NULL,
 PRIMARY KEY (tenant_id,client_id,owner_jiacn,idem_key),
 UNIQUE KEY uk_supply_version (tenant_id,client_id,agent_id,template_id,slot,revision_no),
 UNIQUE KEY uk_supply_offer (tenant_id,client_id,offer_id),
 KEY ix_supply_approval (tenant_id,client_id,owner_jiacn,agent_id,approval_digest,revision_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
