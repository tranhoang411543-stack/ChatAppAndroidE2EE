CREATE TABLE direct_calls (
    id UUID PRIMARY KEY,
    conversation_id UUID NOT NULL,
    key_id UUID NOT NULL,
    caller_user_id UUID NOT NULL REFERENCES user_accounts(id),
    callee_user_id UUID NOT NULL REFERENCES user_accounts(id),
    caller_device_id UUID NOT NULL REFERENCES devices(id),
    callee_device_id UUID NOT NULL REFERENCES devices(id),
    media_kind VARCHAR(8) NOT NULL CHECK (media_kind IN ('AUDIO', 'VIDEO')),
    state VARCHAR(10) NOT NULL CHECK (state IN ('RINGING', 'ACTIVE', 'DECLINED', 'ENDED')),
    offer BYTEA CHECK (octet_length(offer) BETWEEN 29 AND 49152),
    answer BYTEA CHECK (octet_length(answer) BETWEEN 29 AND 49152),
    expires_at TIMESTAMPTZ NOT NULL,
    caller_seen_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    callee_seen_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    FOREIGN KEY (conversation_id, key_id) REFERENCES conversation_keys(conversation_id, key_id) ON DELETE CASCADE,
    CHECK (caller_user_id <> callee_user_id AND caller_device_id <> callee_device_id),
    CHECK (
        (state = 'RINGING' AND offer IS NOT NULL AND answer IS NULL) OR
        (state = 'ACTIVE' AND offer IS NOT NULL AND answer IS NOT NULL) OR
        (state IN ('DECLINED', 'ENDED') AND offer IS NULL AND answer IS NULL)
    )
);

CREATE INDEX idx_direct_calls_caller ON direct_calls (caller_user_id, expires_at) WHERE state IN ('RINGING', 'ACTIVE');
CREATE INDEX idx_direct_calls_callee ON direct_calls (callee_user_id, expires_at) WHERE state IN ('RINGING', 'ACTIVE');
CREATE INDEX idx_direct_calls_expiry ON direct_calls (expires_at);
