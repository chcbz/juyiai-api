-- Existing auto-order installations only. Old orders have no authorized action.
ALTER TABLE agent_quick_tool_order ADD COLUMN result_action JSON NULL;
