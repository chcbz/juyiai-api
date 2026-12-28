-- Explicit isolated fixture only. No defaults for scope, funds, tariffs, offers or limits.
-- A fee revision and an offer ID name immutable publications; supersede by insertion only.
CREATE TABLE IF NOT EXISTS economy_team_fee (
 tenant_id VARCHAR(50) NOT NULL, client_id VARCHAR(50) NOT NULL,
 fee_revision VARCHAR(100) NOT NULL, fee_bps INT NOT NULL,
 PRIMARY KEY(tenant_id,client_id,fee_revision)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
CREATE TABLE IF NOT EXISTS economy_team_control (
 tenant_id VARCHAR(50) NOT NULL, client_id VARCHAR(50) NOT NULL,
 synthetic_only TINYINT NOT NULL, signing TINYINT NOT NULL, dispatching TINYINT NOT NULL,
 fee_revision VARCHAR(100) NOT NULL, call_micros BIGINT NOT NULL, task_micros BIGINT NOT NULL,
 final_micros BIGINT NOT NULL, daily_micros BIGINT NOT NULL, tripped TINYINT NOT NULL,
 PRIMARY KEY(tenant_id,client_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
CREATE TABLE IF NOT EXISTS economy_team_offer (
 tenant_id VARCHAR(50) NOT NULL, client_id VARCHAR(50) NOT NULL,
 offer_id VARCHAR(100) NOT NULL, template_id VARCHAR(100) NOT NULL, slot_id VARCHAR(100) NOT NULL,
 agent_id VARCHAR(100) NOT NULL, owner_jiacn VARCHAR(100) NOT NULL, binding_id BIGINT NOT NULL,
 revision_no BIGINT NOT NULL, fee_revision VARCHAR(100) NOT NULL, gross_wen BIGINT NOT NULL,
 valid_until_ms BIGINT NOT NULL, accepted TINYINT NOT NULL,
 PRIMARY KEY(tenant_id,client_id,offer_id),
 UNIQUE KEY uk_team_publication(tenant_id,client_id,template_id,slot_id,agent_id,revision_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
-- A positive attestation for a dedicated synthetic account, never a balance or a transfer permission.
CREATE TABLE IF NOT EXISTS economy_team_eligibility (
 tenant_id VARCHAR(50) NOT NULL, client_id VARCHAR(50) NOT NULL,
 owner_type VARCHAR(20) NOT NULL, owner_id VARCHAR(100) NOT NULL, owner_jiacn VARCHAR(100) NOT NULL,
 binding_id BIGINT NOT NULL, account_id VARCHAR(100) NOT NULL, funds_class VARCHAR(40) NOT NULL,
 PRIMARY KEY(tenant_id,client_id,owner_type,owner_id), UNIQUE KEY uk_team_account(tenant_id,client_id,account_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
-- economy_task_charge remains the unique S winner. Reassignment never edits its original quote.
CREATE TABLE IF NOT EXISTS economy_team_allocation (
 tenant_id VARCHAR(50) NOT NULL, client_id VARCHAR(50) NOT NULL, owner_jiacn VARCHAR(100) NOT NULL,
 task_id VARCHAR(100) NOT NULL, revision_no BIGINT NOT NULL, reserve_id VARCHAR(100) NOT NULL,
 quote_id VARCHAR(100) NOT NULL, allocation_digest CHAR(64) NOT NULL, previous_digest CHAR(64),
 PRIMARY KEY(tenant_id,client_id,owner_jiacn,task_id,revision_no),
 UNIQUE KEY uk_team_alloc_quote(tenant_id,client_id,quote_id),
 UNIQUE KEY uk_team_alloc_reserve(tenant_id,client_id,reserve_id,revision_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
CREATE TABLE IF NOT EXISTS economy_team_line (
 tenant_id VARCHAR(50) NOT NULL, client_id VARCHAR(50) NOT NULL, reserve_id VARCHAR(100) NOT NULL,
 revision_no BIGINT NOT NULL, slot_id VARCHAR(100) NOT NULL, offer_id VARCHAR(100) NOT NULL,
 agent_id VARCHAR(100) NOT NULL, owner_jiacn VARCHAR(100) NOT NULL, binding_id BIGINT NOT NULL,
 account_id VARCHAR(100) NOT NULL, gross_wen BIGINT NOT NULL, fee_wen BIGINT NOT NULL, net_wen BIGINT NOT NULL,
 PRIMARY KEY(tenant_id,client_id,reserve_id,revision_no,slot_id),
 FOREIGN KEY(tenant_id,client_id,reserve_id,revision_no) REFERENCES economy_team_allocation(tenant_id,client_id,reserve_id,revision_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
CREATE TABLE IF NOT EXISTS economy_team_terminal (
 tenant_id VARCHAR(50) NOT NULL, client_id VARCHAR(50) NOT NULL, reserve_id VARCHAR(100) NOT NULL,
 revision_no BIGINT NOT NULL, allocation_digest CHAR(64) NOT NULL, outcome VARCHAR(20) NOT NULL,
 delivery_id VARCHAR(100), delivery_version BIGINT, batch_sha256 CHAR(64), journal_json LONGTEXT NOT NULL,
 PRIMARY KEY(tenant_id,client_id,reserve_id),
 FOREIGN KEY(tenant_id,client_id,reserve_id,revision_no) REFERENCES economy_team_allocation(tenant_id,client_id,reserve_id,revision_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
CREATE TABLE IF NOT EXISTS economy_team_usage (
 tenant_id VARCHAR(50) NOT NULL, client_id VARCHAR(50) NOT NULL, owner_jiacn VARCHAR(100) NOT NULL,
 task_id VARCHAR(100) NOT NULL, execution_id VARCHAR(100) NOT NULL, allocation_revision BIGINT NOT NULL,
 final_node TINYINT NOT NULL, utc_day DATE NOT NULL, reserved_micros BIGINT NOT NULL,
 state VARCHAR(20) NOT NULL, actual_micros BIGINT,
 PRIMARY KEY(tenant_id,client_id,execution_id),
 KEY idx_team_task_usage(tenant_id,client_id,owner_jiacn,task_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
-- New reservations freeze receipt mode here. Only proven legacy settlements are restored below.
CREATE TABLE IF NOT EXISTS economy_team_meter_required (
 tenant_id VARCHAR(50) NOT NULL, client_id VARCHAR(50) NOT NULL, execution_id VARCHAR(100) NOT NULL,
 PRIMARY KEY(tenant_id,client_id,execution_id),
 FOREIGN KEY(tenant_id,client_id,execution_id) REFERENCES economy_team_usage(tenant_id,client_id,execution_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
CREATE TABLE IF NOT EXISTS economy_team_day (
 tenant_id VARCHAR(50) NOT NULL, client_id VARCHAR(50) NOT NULL, utc_day DATE NOT NULL,
 pending_micros DECIMAL(38,0) NOT NULL, spent_micros DECIMAL(38,0) NOT NULL,
 PRIMARY KEY(tenant_id,client_id,utc_day)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
-- Only trusted isolated meter receipts. Neither a call nor its evidence can move across scopes.
CREATE TABLE IF NOT EXISTS economy_team_meter_receipt (
 tenant_id VARCHAR(50) NOT NULL, client_id VARCHAR(50) NOT NULL, owner_jiacn VARCHAR(100) NOT NULL,
 task_id VARCHAR(100) NOT NULL, execution_id VARCHAR(100) NOT NULL, meter_call_id VARCHAR(100) NOT NULL,
 receipt_sha256 CHAR(64) NOT NULL, actual_micros BIGINT NOT NULL CHECK (actual_micros>0),
 PRIMARY KEY(tenant_id,client_id,execution_id),
 UNIQUE KEY uk_team_meter_call(meter_call_id),
 UNIQUE KEY uk_team_meter_evidence(receipt_sha256),
 FOREIGN KEY(tenant_id,client_id,execution_id) REFERENCES economy_team_usage(tenant_id,client_id,execution_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

-- Run after both meter tables exist, even on partially upgraded fixtures. Scope controls
-- may not be seeded yet. Only the original trusted receipt proves a legacy settlement.
-- TeamPrice.validId counts UTF-16 units. Java strip retains NBSP, figure space and narrow NBSP.
INSERT INTO economy_team_meter_required (tenant_id,client_id,execution_id)
SELECT u.tenant_id,u.client_id,u.execution_id
FROM economy_team_usage u
JOIN economy_team_meter_receipt r
  USING (tenant_id,client_id,owner_jiacn,task_id,execution_id,actual_micros)
LEFT JOIN economy_team_meter_required m USING (tenant_id,client_id,execution_id)
WHERE m.execution_id IS NULL AND u.state='SETTLED' AND u.actual_micros>0
  AND OCTET_LENGTH(CONVERT(r.meter_call_id USING utf16)) BETWEEN 2 AND 200
  AND NOT REGEXP_LIKE(r.meter_call_id,'[[:cntrl:]]')
  AND (NOT REGEXP_LIKE(r.meter_call_id,'^[[:space:]]') OR HEX(LEFT(r.meter_call_id,1)) IN ('C2A0','E28087','E280AF'))
  AND (NOT REGEXP_LIKE(r.meter_call_id,'[[:space:]]$') OR HEX(RIGHT(r.meter_call_id,1)) IN ('C2A0','E28087','E280AF'))
  AND REGEXP_LIKE(r.receipt_sha256,'^[0-9a-f]{64}$','c');
