CREATE TABLE message_reaction_events (
    event_sequence BIGINT GENERATED ALWAYS AS IDENTITY UNIQUE,
    message_id UUID NOT NULL REFERENCES encrypted_messages(id) ON DELETE CASCADE,
    user_id UUID NOT NULL REFERENCES user_accounts(id),
    sender_device_id UUID NOT NULL REFERENCES devices(id),
    client_message_id UUID NOT NULL,
    key_id UUID NOT NULL,
    nonce BYTEA NOT NULL CHECK (octet_length(nonce) = 12),
    ciphertext BYTEA NOT NULL CHECK (octet_length(ciphertext) = 17),
    revision BIGINT NOT NULL,
    PRIMARY KEY (message_id, user_id, client_message_id),
    UNIQUE (message_id, user_id, revision),
    FOREIGN KEY (key_id, nonce) REFERENCES chat_nonces(key_id, nonce)
);

CREATE INDEX idx_message_reaction_events_message_sequence
    ON message_reaction_events (message_id, event_sequence);
