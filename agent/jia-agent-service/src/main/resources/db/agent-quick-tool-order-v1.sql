CREATE TABLE agent_quick_tool_order (
 operation_sha CHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
 request_sha CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 tenant_id VARCHAR(50) NOT NULL, client_id VARCHAR(50) NOT NULL, owner_jiacn VARCHAR(50) NOT NULL, payer VARCHAR(100) NOT NULL,
 code CHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, publication_sha CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 task_id VARCHAR(100) NULL, price_wen BIGINT NULL,
 acceptance_mode VARCHAR(8) NOT NULL DEFAULT 'manual',
 result_action JSON NULL,
 acceptance_status VARCHAR(12) NULL,
 accepted_output_id VARCHAR(100) NULL,
 accepted_hash CHAR(64) NULL,
 next_review_at BIGINT NOT NULL DEFAULT 0,
 review_attempts INT NOT NULL DEFAULT 0,
 activity_fence BIGINT NOT NULL DEFAULT 0, activity_sequence BIGINT NOT NULL DEFAULT 0, activity_waiting BOOLEAN NOT NULL DEFAULT FALSE, activity_changed_at BIGINT NOT NULL DEFAULT 0,
 KEY auto_review (acceptance_status,next_review_at),
 UNIQUE KEY owned_task (tenant_id,client_id,owner_jiacn,task_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
