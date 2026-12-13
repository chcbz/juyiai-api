-- Explicit one-time migration for existing bindings. No rent or lease updates.
ALTER TABLE agent_persona_model ADD COLUMN model_revision BIGINT NOT NULL DEFAULT 1 INVISIBLE;
CREATE TRIGGER agent_persona_model_revision BEFORE UPDATE ON agent_persona_model
FOR EACH ROW SET NEW.model_revision = OLD.model_revision + (NEW.model_id <> OLD.model_id);
