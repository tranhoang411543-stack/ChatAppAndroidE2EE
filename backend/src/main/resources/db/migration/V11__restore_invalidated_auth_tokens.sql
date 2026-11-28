-- Restore the lookup table if it was removed after V10 was applied.
-- Do not backfill session hashes here: the remaining sessions cannot distinguish
-- an explicit account reset from normal expiry or revocation.
CREATE TABLE IF NOT EXISTS invalidated_auth_tokens (
    token_hash BYTEA PRIMARY KEY,
    invalidated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);
