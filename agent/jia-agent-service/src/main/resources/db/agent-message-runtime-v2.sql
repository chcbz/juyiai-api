-- Apply once after v1, before enabling jia.agent.native-message.enabled.
-- Historical receipts have no deadline and are never eligible for pickup.
ALTER TABLE agent_message_receipt
  ADD COLUMN scheduled BOOLEAN,
  ADD COLUMN delivery_sha CHAR(64),
  ADD COLUMN delivery_title VARCHAR(120),
  ADD COLUMN delivery_content MEDIUMTEXT,
  ADD COLUMN deadline BIGINT,
  ADD COLUMN claim_sha CHAR(64),
  ADD INDEX message_expiry (outcome, deadline);
