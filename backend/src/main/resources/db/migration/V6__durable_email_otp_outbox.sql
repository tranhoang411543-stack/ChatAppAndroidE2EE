CREATE TABLE email_otp_outbox (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES user_accounts(id) ON DELETE CASCADE,
    purpose VARCHAR(32) NOT NULL,
    email_verification_code_id UUID REFERENCES email_verification_codes(id) ON DELETE CASCADE,
    password_reset_token_id UUID REFERENCES password_reset_tokens(id) ON DELETE CASCADE,
    encrypted_code BYTEA,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    attempt_count SMALLINT NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ NOT NULL,
    locked_until TIMESTAMPTZ,
    lease_token UUID,
    created_at TIMESTAMPTZ NOT NULL,
    sent_at TIMESTAMPTZ,
    last_error_code VARCHAR(64),
    CONSTRAINT email_otp_outbox_purpose_check CHECK (
        (purpose = 'EMAIL_VERIFICATION'
            AND email_verification_code_id IS NOT NULL
            AND password_reset_token_id IS NULL)
        OR
        (purpose = 'PASSWORD_RESET'
            AND email_verification_code_id IS NULL
            AND password_reset_token_id IS NOT NULL)
    ),
    CONSTRAINT email_otp_outbox_status_check CHECK (
        status IN ('PENDING', 'PROCESSING', 'SENT', 'FAILED', 'CANCELLED', 'EXPIRED')
    ),
    CONSTRAINT email_otp_outbox_attempt_count_check CHECK (attempt_count >= 0),
    CONSTRAINT email_otp_outbox_payload_check CHECK (
        (status IN ('PENDING', 'PROCESSING') AND encrypted_code IS NOT NULL)
        OR (status IN ('SENT', 'FAILED', 'CANCELLED', 'EXPIRED') AND encrypted_code IS NULL)
    ),
    CONSTRAINT email_otp_outbox_lease_check CHECK (
        (status = 'PROCESSING' AND locked_until IS NOT NULL AND lease_token IS NOT NULL)
        OR (status <> 'PROCESSING' AND locked_until IS NULL AND lease_token IS NULL)
    )
);

CREATE UNIQUE INDEX email_otp_outbox_verification_code_uq
    ON email_otp_outbox(email_verification_code_id)
    WHERE email_verification_code_id IS NOT NULL;

CREATE UNIQUE INDEX email_otp_outbox_password_reset_token_uq
    ON email_otp_outbox(password_reset_token_id)
    WHERE password_reset_token_id IS NOT NULL;

CREATE INDEX email_otp_outbox_pending_idx
    ON email_otp_outbox(next_attempt_at, created_at)
    WHERE status = 'PENDING';

CREATE INDEX email_otp_outbox_processing_lease_idx
    ON email_otp_outbox(locked_until)
    WHERE status = 'PROCESSING';

CREATE INDEX email_otp_outbox_user_status_idx
    ON email_otp_outbox(user_id, purpose, status);

CREATE INDEX email_otp_outbox_terminal_created_idx
    ON email_otp_outbox(created_at)
    WHERE status IN ('SENT', 'FAILED', 'CANCELLED', 'EXPIRED');
