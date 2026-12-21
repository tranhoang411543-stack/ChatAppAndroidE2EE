ALTER TABLE direct_call_history ADD COLUMN IF NOT EXISTS call_id UUID;

UPDATE direct_call_history SET call_id = id WHERE call_id IS NULL;

ALTER TABLE direct_call_history ALTER COLUMN call_id SET NOT NULL;

CREATE UNIQUE INDEX IF NOT EXISTS direct_call_history_call_id_key ON direct_call_history (call_id);
