CREATE TABLE pending_registrations (
    id UUID PRIMARY KEY,
    email VARCHAR(254) NOT NULL,
    handle VARCHAR(32),
    display_name VARCHAR(80),
    password_hash VARCHAR(512),
    verified_user_id UUID REFERENCES user_accounts(id) ON DELETE CASCADE,
    completed_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pending_registration_data_check CHECK (
        (verified_user_id IS NULL AND handle IS NOT NULL AND display_name IS NOT NULL AND password_hash IS NOT NULL)
        OR (verified_user_id IS NOT NULL AND handle IS NULL AND display_name IS NULL AND password_hash IS NULL)
    )
);

CREATE INDEX pending_registration_email_created_idx ON pending_registrations(email, created_at DESC);

ALTER TABLE email_verification_codes
    ALTER COLUMN user_id DROP NOT NULL,
    ADD COLUMN pending_registration_id UUID REFERENCES pending_registrations(id) ON DELETE CASCADE,
    ADD CONSTRAINT email_verification_owner_check CHECK (
        (user_id IS NOT NULL AND pending_registration_id IS NULL)
        OR (user_id IS NULL AND pending_registration_id IS NOT NULL)
    );

CREATE INDEX email_verification_pending_created_idx
    ON email_verification_codes(pending_registration_id, created_at DESC);

ALTER TABLE email_otp_outbox ALTER COLUMN user_id DROP NOT NULL;
