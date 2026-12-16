-- Additive only. Streams and targets are resolved by server adapters, not supplied as arbitrary client keys.
CREATE TABLE user_stream_receipt (
  tenant_id VARCHAR(50) NOT NULL, owner_jiacn VARCHAR(50) NOT NULL, client_id VARCHAR(50) NOT NULL,
  stream_kind VARCHAR(48) NOT NULL, stream_id VARCHAR(128) NOT NULL, generation BIGINT NOT NULL,
  position_no BIGINT NOT NULL, producer_kind VARCHAR(32) NOT NULL, producer_id VARCHAR(128) NOT NULL,
  event_key VARCHAR(128) NOT NULL, item_id VARCHAR(128) NOT NULL,
  seen BOOLEAN NOT NULL DEFAULT FALSE, committed_at BIGINT NOT NULL,
  PRIMARY KEY (tenant_id,owner_jiacn,client_id,stream_kind,stream_id,generation,position_no),
  UNIQUE KEY uq_stream_event (tenant_id,owner_jiacn,client_id,stream_kind,stream_id,generation,producer_kind,producer_id,event_key),
  UNIQUE KEY uq_stream_item (tenant_id,owner_jiacn,client_id,stream_kind,stream_id,generation,item_id),
  KEY ix_stream_unseen (tenant_id,owner_jiacn,client_id,stream_kind,seen,stream_id,generation,position_no),
  CHECK (position_no>0 AND generation>0 AND seen IN (0,1))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
CREATE TABLE user_subject_pin (
  tenant_id VARCHAR(50) NOT NULL, owner_jiacn VARCHAR(50) NOT NULL, client_id VARCHAR(50) NOT NULL,
  scope_kind VARCHAR(48) NOT NULL, subject_kind VARCHAR(32) NOT NULL, subject_id VARCHAR(128) NOT NULL,
  pinned BOOLEAN NOT NULL, revision BIGINT NOT NULL,
  PRIMARY KEY (tenant_id,owner_jiacn,client_id,scope_kind,subject_kind,subject_id),
  CHECK (revision>=0 AND pinned IN (0,1))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
