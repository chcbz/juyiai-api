-- Apply once before enabling manual drafts. Retain the key after tool deletion:
-- a delayed retry must never recreate an old private draft or reuse a shared code.
CREATE TABLE agent_quick_tool_idea_request (
  request_sha CHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
  document_sha CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  code CHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE
) ENGINE=InnoDB;
