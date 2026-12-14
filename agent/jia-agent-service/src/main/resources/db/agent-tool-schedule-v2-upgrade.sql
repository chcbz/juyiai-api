-- Existing v1 installations only. No cursor rewrite or replay. Upgrade all dispatchers before enabling new writers.
ALTER TABLE agent_tool_schedule
  ADD COLUMN rule_json JSON,
  ADD COLUMN completed BIGINT NOT NULL DEFAULT 0,
  ADD COLUMN previous_at BIGINT;
