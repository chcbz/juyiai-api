ALTER TABLE agent_quick_tool_order
 ADD COLUMN acceptance_mode VARCHAR(8) NOT NULL DEFAULT 'manual',
 ADD COLUMN acceptance_status VARCHAR(12) NULL,
 ADD COLUMN accepted_output_id VARCHAR(100) NULL,
 ADD COLUMN accepted_hash CHAR(64) NULL,
 ADD COLUMN next_review_at BIGINT NOT NULL DEFAULT 0,
 ADD COLUMN review_attempts INT NOT NULL DEFAULT 0,
 ADD KEY auto_review (acceptance_status,next_review_at);
