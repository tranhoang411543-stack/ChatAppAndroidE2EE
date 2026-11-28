-- Keep only one-way hashes of prior session tokens so connected app installs can
-- recognize this reset and erase their local key/cache data on the next request.
CREATE TABLE invalidated_auth_tokens (
    token_hash BYTEA PRIMARY KEY,
    invalidated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

INSERT INTO invalidated_auth_tokens (token_hash)
SELECT access_token_hash FROM auth_sessions
ON CONFLICT (token_hash) DO NOTHING;

INSERT INTO invalidated_auth_tokens (token_hash)
SELECT refresh_token_hash FROM auth_sessions
ON CONFLICT (token_hash) DO NOTHING;

-- The user explicitly requested a clean demo reset before enabling the new
-- single-device/key-holder policy. Cascading truncation removes account-owned
-- rows (including sessions, MFA credentials, chats, messages and key envelopes).
TRUNCATE TABLE user_accounts CASCADE;

CREATE TABLE backend_maintenance_actions (
    action_key VARCHAR(120) PRIMARY KEY,
    completed_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE UNIQUE INDEX uq_active_device_per_user
    ON devices (user_id) WHERE device_status = 'ACTIVE';

CREATE TABLE device_switch_requests (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES user_accounts(id) ON DELETE CASCADE,
    source_device_id UUID NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
    target_device_id UUID NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
    status VARCHAR(32) NOT NULL,
    transfer_token_hash BYTEA UNIQUE,
    transfer_token_expires_at TIMESTAMPTZ,
    expires_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    approved_at TIMESTAMPTZ,
    keys_ready_at TIMESTAMPTZ,
    completed_at TIMESTAMPTZ,
    CONSTRAINT chk_device_switch_status CHECK (status IN (
        'WAITING_SOURCE_APPROVAL', 'TRANSFERRING_KEYS', 'KEYS_READY',
        'COMPLETED', 'CANCELLED', 'REJECTED', 'EXPIRED'
    )),
    CONSTRAINT chk_device_switch_pair CHECK (source_device_id <> target_device_id),
    CONSTRAINT chk_device_switch_token_state CHECK (
        (transfer_token_hash IS NULL AND transfer_token_expires_at IS NULL)
        OR (transfer_token_hash IS NOT NULL AND transfer_token_expires_at IS NOT NULL)
    )
);

CREATE UNIQUE INDEX uq_open_device_switch_per_user
    ON device_switch_requests (user_id)
    WHERE status IN ('WAITING_SOURCE_APPROVAL', 'TRANSFERRING_KEYS', 'KEYS_READY');

CREATE INDEX idx_device_switch_target_status
    ON device_switch_requests (target_device_id, status, created_at DESC);
