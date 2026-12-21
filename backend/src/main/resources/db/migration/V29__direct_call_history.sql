ALTER TABLE direct_calls ADD COLUMN connected_at TIMESTAMPTZ;

CREATE TABLE direct_call_history (
    id UUID PRIMARY KEY,
    conversation_id UUID NOT NULL REFERENCES conversations(id) ON DELETE CASCADE,
    sender_device_id UUID NOT NULL REFERENCES devices(id),
    sequence_number BIGINT NOT NULL CHECK (sequence_number > 0),
    media_kind VARCHAR(8) NOT NULL CHECK (media_kind IN ('AUDIO', 'VIDEO')),
    outcome VARCHAR(10) NOT NULL CHECK (outcome IN ('COMPLETED', 'CANCELLED', 'DECLINED', 'MISSED', 'FAILED')),
    duration_seconds INTEGER,
    created_at TIMESTAMPTZ NOT NULL,
    UNIQUE (conversation_id, sequence_number),
    CHECK (
        (outcome = 'COMPLETED' AND duration_seconds IS NOT NULL AND duration_seconds >= 0) OR
        (outcome <> 'COMPLETED' AND duration_seconds IS NULL)
    )
);

CREATE VIEW conversation_timeline_entries AS
SELECT id, conversation_id, sender_device_id, client_message_id, sequence_number, key_id,
       packet_kind, nonce, ciphertext, created_at, context_nonce, context_ciphertext, recalled_at,
       NULL::varchar AS media_kind, NULL::varchar AS outcome, NULL::integer AS duration_seconds
FROM encrypted_messages
UNION ALL
SELECT id, conversation_id, sender_device_id, id AS client_message_id, sequence_number, NULL::uuid AS key_id,
       'CALL_HISTORY' AS packet_kind, NULL::bytea AS nonce, NULL::bytea AS ciphertext, created_at,
       NULL::bytea AS context_nonce, NULL::bytea AS context_ciphertext, NULL::timestamptz AS recalled_at,
       media_kind, outcome, duration_seconds
FROM direct_call_history;
