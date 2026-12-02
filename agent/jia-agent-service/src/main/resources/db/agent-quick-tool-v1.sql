-- Explicit migration. Draft edits never change the public snapshot until publish.
CREATE TABLE agent_quick_tool (
  code CHAR(24) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
  tenant_id VARCHAR(128) NOT NULL, client_id VARCHAR(128) NOT NULL, owner_jiacn VARCHAR(128) NOT NULL,
  revision BIGINT NOT NULL, draft_json JSON NOT NULL, published_json JSON NULL,
  listed BOOLEAN NOT NULL DEFAULT FALSE, changed_at BIGINT NOT NULL,
  INDEX tool_owner (tenant_id,client_id,owner_jiacn), INDEX tool_list (listed,changed_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
