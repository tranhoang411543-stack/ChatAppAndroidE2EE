ALTER TABLE user_accounts
    ADD COLUMN account_ecdh_public_key BYTEA,
    ADD COLUMN account_ecdh_key_version INTEGER,
    ADD COLUMN account_ecdh_signature BYTEA,
    ADD COLUMN account_ecdh_signing_public_key BYTEA,
    ADD COLUMN account_ecdh_signer_device_id UUID;

ALTER TABLE user_accounts
    ADD CONSTRAINT chk_account_ecdh_bundle_complete CHECK (
        (account_ecdh_public_key IS NULL AND account_ecdh_key_version IS NULL
            AND account_ecdh_signature IS NULL AND account_ecdh_signing_public_key IS NULL
            AND account_ecdh_signer_device_id IS NULL)
        OR (account_ecdh_public_key IS NOT NULL AND account_ecdh_key_version IS NOT NULL
            AND account_ecdh_key_version > 0 AND account_ecdh_signature IS NOT NULL
            AND account_ecdh_signing_public_key IS NOT NULL AND account_ecdh_signer_device_id IS NOT NULL)
    );

ALTER TABLE device_switch_requests
    ADD COLUMN source_password_verified_at TIMESTAMPTZ,
    ADD COLUMN account_key_confirmed_at TIMESTAMPTZ,
    ADD COLUMN source_reauth_failed_attempts INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN source_reauth_locked_until TIMESTAMPTZ;

ALTER TABLE device_switch_requests
    ADD CONSTRAINT chk_device_switch_reauth_attempts CHECK (source_reauth_failed_attempts >= 0);
