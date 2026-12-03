CREATE TABLE agent_quick_tool_order (
 operation_sha CHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
 request_sha CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 tenant_id VARCHAR(50) NOT NULL, client_id VARCHAR(50) NOT NULL, owner_jiacn VARCHAR(50) NOT NULL, payer VARCHAR(100) NOT NULL,
 code CHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, publication_sha CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 task_id VARCHAR(100) NULL, price_wen BIGINT NULL,
 UNIQUE KEY owned_task (tenant_id,client_id,owner_jiacn,task_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
