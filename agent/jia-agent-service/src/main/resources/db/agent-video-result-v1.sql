-- Opt-in. Never backfill orders. Preserve terminal operation ids across restarts.
CREATE TABLE agent_video_result (
 operation_sha CHAR(64) PRIMARY KEY, binding_sha CHAR(64) NOT NULL,
 source_sha CHAR(64) NOT NULL, source_text MEDIUMTEXT, deadline BIGINT NOT NULL,
 phase VARCHAR(16) NOT NULL, next_at BIGINT NOT NULL, claim_sha CHAR(64),
 material_sha CHAR(64), bvid VARCHAR(12),
 UNIQUE KEY video_public_work (bvid), INDEX video_pickup(binding_sha,phase,next_at),
 INDEX video_expiry(phase,deadline)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
