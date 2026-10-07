ALTER TABLE user_accounts DROP CONSTRAINT chk_user_account_status;

ALTER TABLE user_accounts
    ADD COLUMN phone_e164 VARCHAR(16),
    ALTER COLUMN account_status SET DEFAULT 'PENDING_EMAIL_VERIFICATION',
    ADD CONSTRAINT uq_user_accounts_phone_e164 UNIQUE (phone_e164),
    ADD CONSTRAINT chk_user_account_status CHECK (
        account_status IN ('PENDING_EMAIL_VERIFICATION', 'ACTIVE', 'SUSPENDED', 'CLOSED')
    ),
    ADD CONSTRAINT chk_user_account_phone_e164 CHECK (
        phone_e164 IS NULL OR phone_e164 ~ '^\+[1-9][0-9]{7,14}$'
    );

CREATE TABLE email_verification_codes (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES user_accounts(id),
    code_hash BYTEA NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    consumed_at TIMESTAMPTZ,
    failed_attempts SMALLINT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT chk_email_verification_attempts CHECK (failed_attempts >= 0),
    CONSTRAINT chk_email_verification_expiry CHECK (expires_at > created_at)
);

CREATE INDEX idx_email_verification_codes_user_created
    ON email_verification_codes (user_id, created_at DESC);

CREATE TABLE phone_verification_codes (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES user_accounts(id),
    phone_e164 VARCHAR(16) NOT NULL,
    code_hash BYTEA NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    consumed_at TIMESTAMPTZ,
    failed_attempts SMALLINT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT chk_phone_verification_phone_e164 CHECK (
        phone_e164 ~ '^\+[1-9][0-9]{7,14}$'
    ),
    CONSTRAINT chk_phone_verification_attempts CHECK (failed_attempts >= 0),
    CONSTRAINT chk_phone_verification_expiry CHECK (expires_at > created_at)
);

CREATE INDEX idx_phone_verification_codes_user_created
    ON phone_verification_codes (user_id, created_at DESC);

CREATE INDEX idx_phone_verification_codes_phone_created
    ON phone_verification_codes (phone_e164, created_at DESC);
