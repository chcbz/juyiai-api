-- Frozen pre-retirement fixture from API c138908030; NEVER install in production.
-- Explicit maintenance only; empty tables enable no group.
CREATE TABLE IF NOT EXISTS economy_task_estimator_evidence (
    tenant_id VARCHAR(50) NOT NULL, client_id VARCHAR(50) NOT NULL, owner_jiacn VARCHAR(100) NOT NULL,
    group_sha CHAR(64) NOT NULL, receipt_sha CHAR(64) NOT NULL, receipt_json LONGTEXT NOT NULL,
    PRIMARY KEY(tenant_id,client_id,owner_jiacn,group_sha,receipt_sha)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
CREATE TABLE IF NOT EXISTS economy_task_estimator_current (
    tenant_id VARCHAR(50) NOT NULL, client_id VARCHAR(50) NOT NULL, owner_jiacn VARCHAR(100) NOT NULL,
    group_sha CHAR(64) NOT NULL, generation BIGINT NOT NULL, receipt_sha CHAR(64) DEFAULT NULL,
    PRIMARY KEY(tenant_id,client_id,owner_jiacn,group_sha),
    CONSTRAINT fk_estimator_evidence FOREIGN KEY(tenant_id,client_id,owner_jiacn,group_sha,receipt_sha)
        REFERENCES economy_task_estimator_evidence(tenant_id,client_id,owner_jiacn,group_sha,receipt_sha)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
-- Maintenance only. No grants, projections or changes to existing history.
CREATE TABLE economy_task_benchmark_use_grant (
 tenant_id VARCHAR(50) NOT NULL, client_id VARCHAR(50) NOT NULL, owner_jiacn VARCHAR(100) NOT NULL,
 group_sha CHAR(64) NOT NULL, generation BIGINT NOT NULL, receipt_sha CHAR(64) NOT NULL,
 sample_id CHAR(64) NOT NULL, observation_sha CHAR(64) NOT NULL, authority_ref VARCHAR(255) NOT NULL,
 PRIMARY KEY(tenant_id,client_id,owner_jiacn,group_sha,generation,sample_id),
 CHECK(generation>0 AND LENGTH(TRIM(authority_ref))>0),
 FOREIGN KEY(tenant_id,client_id,owner_jiacn,group_sha,receipt_sha) REFERENCES economy_task_estimator_evidence(tenant_id,client_id,owner_jiacn,group_sha,receipt_sha)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
CREATE TABLE economy_task_benchmark_use_stop (
 tenant_id VARCHAR(50) NOT NULL, client_id VARCHAR(50) NOT NULL, owner_jiacn VARCHAR(100) NOT NULL,
 group_sha CHAR(64) NOT NULL, generation BIGINT NOT NULL, sample_id CHAR(64) NOT NULL,
 PRIMARY KEY(tenant_id,client_id,owner_jiacn,group_sha,generation,sample_id),
 FOREIGN KEY(tenant_id,client_id,owner_jiacn,group_sha,generation,sample_id) REFERENCES economy_task_benchmark_use_grant(tenant_id,client_id,owner_jiacn,group_sha,generation,sample_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
CREATE TABLE economy_task_benchmark_use_projection (
 tenant_id VARCHAR(50) NOT NULL, client_id VARCHAR(50) NOT NULL, owner_jiacn VARCHAR(100) NOT NULL,
 group_sha CHAR(64) NOT NULL, generation BIGINT NOT NULL, sample_id CHAR(64) NOT NULL,
 evidence_revision BIGINT NOT NULL, review_sha CHAR(64) NOT NULL, terminal_fact VARCHAR(100) NOT NULL, operations LONGTEXT NOT NULL,
 PRIMARY KEY(tenant_id,client_id,owner_jiacn,group_sha,generation,sample_id),
 FOREIGN KEY(tenant_id,client_id,owner_jiacn,group_sha,generation,sample_id) REFERENCES economy_task_benchmark_use_grant(tenant_id,client_id,owner_jiacn,group_sha,generation,sample_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
-- Acquire the parent before inserting a stop, even under READ COMMITTED. No absent-row lock assumption.
CREATE TRIGGER economy_benchmark_stop_lock BEFORE INSERT ON economy_task_benchmark_use_stop
FOR EACH ROW SET NEW.generation=(SELECT g.generation FROM economy_task_benchmark_use_grant g
 WHERE g.tenant_id=NEW.tenant_id AND g.client_id=NEW.client_id AND g.owner_jiacn=NEW.owner_jiacn
 AND g.group_sha=NEW.group_sha AND g.generation=NEW.generation AND g.sample_id=NEW.sample_id FOR UPDATE);
-- Optional derived history read representation. The sample owns its lifetime; never a source of eligibility.
CREATE TABLE economy_history_feature_projection (
    sample_id CHAR(64) PRIMARY KEY, sample_revision BIGINT NOT NULL, quote_id VARCHAR(100) NOT NULL,
    envelope_sha CHAR(64) NOT NULL, resolved_sha CHAR(64) NOT NULL,
    recommendation_id VARCHAR(100), preparation_sha CHAR(64), feature_meta LONGTEXT NOT NULL, vector_bytes BLOB NOT NULL,
    CONSTRAINT fk_history_feature_sample FOREIGN KEY (sample_id) REFERENCES economy_task_cost_sample(sample_id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
