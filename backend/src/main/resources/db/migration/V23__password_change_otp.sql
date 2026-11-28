CREATE TABLE password_change_challenges (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES user_accounts(id) ON DELETE CASCADE,
    device_id UUID NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
    session_id UUID NOT NULL REFERENCES auth_sessions(id) ON DELETE CASCADE,
    method VARCHAR(8) NOT NULL CHECK (method IN ('TOTP', 'EMAIL')),
    email_code_id UUID UNIQUE REFERENCES email_verification_codes(id) ON DELETE CASCADE,
    failed_attempts SMALLINT NOT NULL DEFAULT 0 CHECK (failed_attempts >= 0),
    created_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    verified_at TIMESTAMPTZ,
    consumed_at TIMESTAMPTZ,
    cancelled_at TIMESTAMPTZ,
    CHECK (expires_at > created_at),
    CHECK ((method = 'EMAIL' AND email_code_id IS NOT NULL) OR (method = 'TOTP' AND email_code_id IS NULL)),
    CHECK (consumed_at IS NULL OR verified_at IS NOT NULL)
);

CREATE INDEX password_change_challenges_user_created_idx
    ON password_change_challenges(user_id, created_at DESC);

CREATE UNIQUE INDEX password_change_challenges_one_active_idx
    ON password_change_challenges(user_id) WHERE consumed_at IS NULL AND cancelled_at IS NULL;

ALTER TABLE email_otp_outbox DROP CONSTRAINT email_otp_outbox_purpose_check;
ALTER TABLE email_otp_outbox ADD CONSTRAINT email_otp_outbox_purpose_check CHECK (
    (purpose IN ('EMAIL_VERIFICATION', 'DEVICE_SWITCH', 'PASSWORD_CHANGE')
        AND email_verification_code_id IS NOT NULL AND password_reset_token_id IS NULL)
    OR (purpose = 'PASSWORD_RESET'
        AND email_verification_code_id IS NULL AND password_reset_token_id IS NOT NULL)
);
