-- Apply once before enabling chat.private-inbox.enabled; never backfill old turns.
CREATE TABLE chat_private_reply (
  tenant_id VARCHAR(50) NOT NULL, owner_jiacn VARCHAR(50) NOT NULL, client_id VARCHAR(50) NOT NULL,
  conversation_id BIGINT NOT NULL, generation BIGINT NOT NULL, reply_seq BIGINT NOT NULL,
  agent_id VARCHAR(100) NOT NULL, request_id VARCHAR(100) NOT NULL, message_id BIGINT NOT NULL,
  seen BOOLEAN NOT NULL DEFAULT FALSE, committed_at BIGINT NOT NULL,
  PRIMARY KEY (tenant_id,owner_jiacn,client_id,conversation_id,generation,reply_seq),
  UNIQUE KEY uq_private_request (tenant_id,owner_jiacn,client_id,request_id),
  UNIQUE KEY uq_private_message (tenant_id,owner_jiacn,client_id,message_id),
  KEY ix_private_unseen (tenant_id,owner_jiacn,client_id,seen,agent_id,conversation_id,generation,reply_seq)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
CREATE TABLE chat_private_pin (
  tenant_id VARCHAR(50) NOT NULL, owner_jiacn VARCHAR(50) NOT NULL, client_id VARCHAR(50) NOT NULL,
  agent_id VARCHAR(100) NOT NULL, pinned BOOLEAN NOT NULL, revision BIGINT NOT NULL,
  PRIMARY KEY (tenant_id,owner_jiacn,client_id,agent_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
