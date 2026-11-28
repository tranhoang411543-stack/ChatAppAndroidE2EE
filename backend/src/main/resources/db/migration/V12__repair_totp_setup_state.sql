-- Add the failure timestamp expected by the current TOTP service without
-- rewriting an already-applied migration.
ALTER TABLE user_totp_credentials
    ADD COLUMN IF NOT EXISTS last_failed_at TIMESTAMPTZ;

-- Pending enrollment is not an enabled factor. Clear interrupted setup attempts
-- so the next enrollment starts with a newly generated secret and clean counters.
DELETE FROM user_totp_credentials
WHERE status = 'PENDING';
