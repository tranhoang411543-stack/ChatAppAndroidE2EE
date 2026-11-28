ALTER TABLE devices
    ADD COLUMN mfa_verified_at TIMESTAMPTZ;

CREATE TABLE user_totp_credentials (
    user_id UUID PRIMARY KEY REFERENCES user_accounts(id) ON DELETE CASCADE,
    status VARCHAR(16) NOT NULL,
    secret_nonce BYTEA NOT NULL,
    encrypted_secret BYTEA NOT NULL,
    setup_expires_at TIMESTAMPTZ,
    enabled_at TIMESTAMPTZ,
    last_accepted_time_step BIGINT,
    failed_attempts SMALLINT NOT NULL DEFAULT 0,
    last_failed_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT chk_user_totp_status CHECK (status IN ('PENDING', 'ENABLED')),
    CONSTRAINT chk_user_totp_nonce CHECK (octet_length(secret_nonce) = 12),
    CONSTRAINT chk_user_totp_ciphertext CHECK (octet_length(encrypted_secret) >= 32),
    CONSTRAINT chk_user_totp_attempts CHECK (failed_attempts >= 0),
    CONSTRAINT chk_user_totp_state CHECK (
        (status = 'PENDING' AND setup_expires_at IS NOT NULL AND enabled_at IS NULL)
        OR (status = 'ENABLED' AND setup_expires_at IS NULL AND enabled_at IS NOT NULL)
    )
);

CREATE TABLE user_totp_recovery_codes (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES user_totp_credentials(user_id) ON DELETE CASCADE,
    code_hash BYTEA NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    consumed_at TIMESTAMPTZ,
    CONSTRAINT uq_user_totp_recovery_hash UNIQUE (user_id, code_hash)
);

CREATE INDEX idx_user_totp_recovery_available
    ON user_totp_recovery_codes (user_id, created_at)
    WHERE consumed_at IS NULL;

CREATE TABLE login_totp_challenges (
    id UUID PRIMARY KEY,
    token_hash BYTEA NOT NULL UNIQUE,
    user_id UUID NOT NULL REFERENCES user_accounts(id) ON DELETE CASCADE,
    device_id UUID NOT NULL,
    device_fingerprint VARCHAR(128) NOT NULL,
    device_registration JSONB,
    expires_at TIMESTAMPTZ NOT NULL,
    failed_attempts SMALLINT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    consumed_at TIMESTAMPTZ,
    CONSTRAINT chk_login_totp_attempts CHECK (failed_attempts >= 0),
    CONSTRAINT chk_login_totp_expiry CHECK (expires_at > created_at)
);

CREATE INDEX idx_login_totp_challenges_user_created
    ON login_totp_challenges (user_id, created_at DESC);

CREATE TABLE device_login_proof_nonces (
    device_id UUID NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
    nonce_hash BYTEA NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (device_id, nonce_hash)
);

CREATE INDEX idx_device_login_proof_nonce_created
    ON device_login_proof_nonces (created_at);
